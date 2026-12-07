package com.example.social.server.service;

import com.example.social.server.exception.*;

import com.example.social.server.entity.Comment;
import com.example.social.server.entity.Post;
import com.example.social.server.entity.PostLike;
import com.example.social.server.entity.Tag;
import com.example.social.server.entity.User;
import com.example.social.server.repository.CommentRepository;
import com.example.social.server.repository.FollowersRepository;
import com.example.social.server.repository.PostEmbeddingRepository;
import com.example.social.server.repository.PostLikeRepository;
import com.example.social.server.repository.PostRepository;
import com.example.social.server.repository.UserInterestRepository;
import com.example.social.server.repository.UserRepository;
import com.example.social.shared.dto.PostResponseDto;
import com.example.social.shared.dto.RecommendationDto;
import com.example.social.shared.dto.SimilarUserDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Service
public class RecommendationService {

    private static final Logger log = LoggerFactory.getLogger(RecommendationService.class);

    private static final double POPULARITY_WEIGHT = 0.20;
    private static final double ITEM_CF_WEIGHT = 0.25;
    private static final double GRAPH_SIM_WEIGHT = 0.20;
    private static final double SEMANTIC_WEIGHT = 0.20;
    private static final double RECENCY_WEIGHT = 0.15;
    private static final double FOLLOWED_BONUS = 0.3;

    private static final double LIKE_REACTION_WEIGHT = 1.0;
    private static final double COMMENT_REACTION_WEIGHT = 1.5;

    private static final int POPULARITY_WINDOW_DAYS = 7;
    private static final int DEFAULT_LIMIT = 30;
    private static final int MAX_CO_REACTORS = 20;
    private static final int SIMILAR_USERS_TOP_N = 10;
    /** MMR обирає зі стількох найрелевантніших кандидатів: limit × 3. */
    private static final int MMR_POOL_FACTOR = 3;
    /** Холодний старт: скільки найновіших постів обраних тем додати до кандидатів. */
    private static final int INTEREST_CANDIDATES = 60;
    /** Холодний старт: зі скількома найвподобанішими постами обраних тем порівнюється текст кандидата. */
    private static final int INTEREST_SEEDS = 20;

    /**
     * Вагові коефіцієнти гібридної оцінки (3.1), λ для MMR-перестановки і частка постів інших спільнот.
     * mmrLambda й outsideShare на оцінку окремого поста не впливають — лише на склад і порядок стрічки.
     *
     * @param outsideShare частка постів з інших спільнот Louvain у стрічці (0 — вимкнено, до 0.5),
     *                     див. {@link CommunityDiversifier}
     */
    public record Weights(double popularity, double itemCf, double graphSim,
                          double semantic, double recency, double followedBonus,
                          double mmrLambda, double outsideShare) {
        public static final Weights DEFAULT = new Weights(
                POPULARITY_WEIGHT, ITEM_CF_WEIGHT, GRAPH_SIM_WEIGHT,
                SEMANTIC_WEIGHT, RECENCY_WEIGHT, FOLLOWED_BONUS, 1.0, 0.0);
    }

    /** Нормалізовані оцінки компонентів для одного кандидата (до зважування). */
    public record CandidateScores(Post post, long postId, long authorId, long likesInWindow,
                                  double popularity, double itemCf, double graphSim,
                                  double semantic, double recency, long postAgeHours,
                                  boolean followed) {
        public double total(Weights w) {
            return w.popularity() * popularity
                    + w.itemCf() * itemCf
                    + w.graphSim() * graphSim
                    + w.semantic() * semantic
                    + w.recency() * recency
                    + (followed ? w.followedBonus() : 0.0);
        }
    }

    private final PostRepository postRepository;
    private final PostLikeRepository postLikeRepository;
    private final CommentRepository commentRepository;
    private final FollowersRepository followersRepository;
    private final UserRepository userRepository;
    private final UserSimilarityService userSimilarityService;
    private final PostEmbeddingRepository postEmbeddingRepository;
    private final PostService postService;

    private final RecommendationWeightsService weightsService;
    private final CommunityGraph communityGraph;
    private final UserInterestRepository interestRepository;
    private final NeuralRankerService neuralRanker;
    /** λ для MMR: 1 — без перестановки (чиста релевантність), менше — різноманітніша стрічка. */
    /** Ваги, з якими зараз працює стрічка (з БД, а якщо там порожньо — з application.yml). */
    public Weights currentWeights() {
        return weightsService.current();
    }

    public RecommendationService(PostRepository postRepository,
                                 PostLikeRepository postLikeRepository,
                                 CommentRepository commentRepository,
                                 FollowersRepository followersRepository,
                                 UserRepository userRepository,
                                 UserSimilarityService userSimilarityService,
                                 PostEmbeddingRepository postEmbeddingRepository,
                                 PostService postService,
                                 RecommendationWeightsService weightsService,
                                 CommunityGraph communityGraph,
                                 UserInterestRepository interestRepository,
                                 NeuralRankerService neuralRanker) {
        this.postRepository = postRepository;
        this.postLikeRepository = postLikeRepository;
        this.commentRepository = commentRepository;
        this.followersRepository = followersRepository;
        this.userRepository = userRepository;
        this.userSimilarityService = userSimilarityService;
        this.postEmbeddingRepository = postEmbeddingRepository;
        this.postService = postService;
        this.weightsService = weightsService;
        this.communityGraph = communityGraph;
        this.interestRepository = interestRepository;
        this.neuralRanker = neuralRanker;
    }


    @Transactional(readOnly = true)
    public List<PostResponseDto> getHybridFeed(Long currentUserId, int limit) {
        return getHybridFeed(currentUserId, limit, 0);
    }

    /**
     * Сторінка стрічки для нескінченного прокручування: ранжування (з MMR) рахується
     * для перших offset + limit постів, і повертається лише їхній «хвіст» з позиції offset.
     * Коли рекомендовані пости закінчуються, стрічка продовжується рештою постів за датою
     * (від найновіших), тож прокручування не впирається в порожнечу.
     */
    @Transactional(readOnly = true)
    public List<PostResponseDto> getHybridFeed(Long currentUserId, int limit, int offset) {
        List<ScoredPost> ranked = computeScoredFeed(currentUserId, offset + limit);
        List<ScoredPost> recommended = ranked.subList(Math.min(offset, ranked.size()), ranked.size());
        List<Post> page = recommended.stream()
                .map(ScoredPost::post)
                .collect(Collectors.toCollection(ArrayList::new));

        ChronoSlice slice = chronoSlice(ranked.size(), offset, limit);
        if (slice.take() > 0) {
            // ranked коротший за offset + limit — отже, це ВСІ кандидати; їх у хронології пропускаємо
            List<Long> recommendedIds = ranked.stream().map(s -> s.post().getPostId()).collect(Collectors.toList());
            if (recommendedIds.isEmpty()) {
                recommendedIds = List.of(-1L);   // NOT IN () — синтаксична помилка в SQL
            }
            page.addAll(postRepository.findChronologicalExcluding(
                    currentUserId, recommendedIds, slice.take(), slice.skip()));
        }
        List<PostResponseDto> dtos = postService.toDtos(page, currentUserId);
        // «Чому мені це показано» — лише для рекомендованих; хронологічне продовження без причини
        for (int i = 0; i < recommended.size() && i < dtos.size(); i++) {
            FeedReasons.Explanation e = recommended.get(i).explanation();
            dtos.get(i).setRecommendation(e.reason(), e.details());
        }
        return dtos;
    }

    /** Пост стрічки «Для вас» для аналітики «Моя стрічка»: чи від підписки і чи доданий з іншої спільноти. */
    public record FeedItem(Post post, boolean followed, boolean otherCommunity, String reason) {
    }

    /** Перші limit постів стрічки «Для вас» так, як їх зараз побачить користувач (з MMR і розбавленням). */
    @Transactional(readOnly = true)
    public List<FeedItem> feedItems(Long currentUserId, int limit) {
        return computeScoredFeed(currentUserId, limit).stream()
                .map(sp -> new FeedItem(sp.post(), sp.breakdown().followed(), sp.otherCommunity(),
                        sp.explanation().reason()))
                .collect(Collectors.toList());
    }

    /** Яку частину хронологічного «продовження» взяти: skip — пропустити, take — взяти. */
    record ChronoSlice(int skip, int take) {}

    /**
     * Стрічка = [рекомендовані 0..R) + [хронологічні]. Сторінка [offset, offset + limit):
     * усе, що за межею R, береться з хронології з позиції (offset − R).
     */
    static ChronoSlice chronoSlice(int recommendedCount, int offset, int limit) {
        int end = offset + limit;
        if (recommendedCount >= end) {
            return new ChronoSlice(0, 0);
        }
        int start = Math.max(offset, recommendedCount);
        return new ChronoSlice(start - recommendedCount, end - start);
    }

    @Transactional(readOnly = true)
    public List<PostResponseDto> getHybridFeed(Long currentUserId) {
        return getHybridFeed(currentUserId, DEFAULT_LIMIT);
    }

    @Transactional(readOnly = true)
    public List<RecommendationDto> getHybridFeedDebug(Long currentUserId, int limit) {
        return getHybridFeedDebug(currentUserId, limit, null);
    }

    /** @param mmrLambda λ лише для цього запиту (для порівняння); null — чинне значення з адмін-панелі */
    @Transactional(readOnly = true)
    public List<RecommendationDto> getHybridFeedDebug(Long currentUserId, int limit, Double mmrLambda) {
        double lambda = mmrLambda != null ? mmrLambda : weightsService.current().mmrLambda();
        return computeScoredFeed(currentUserId, limit, lambda).stream()
                .map(this::toDebugDto)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<RecommendationDto> getHybridFeedDebug(Long currentUserId) {
        return getHybridFeedDebug(currentUserId, DEFAULT_LIMIT);
    }

    private List<ScoredPost> computeScoredFeed(Long currentUserId, int limit) {
        return computeScoredFeed(currentUserId, limit, weightsService.current().mmrLambda());
    }

    /**
     * Стрічка: ранжування за формулою (3.1), при λ < 1 — MMR-перестановка для різноманітності змісту,
     * а при outsideShare > 0 — ще й розбавлення постами інших спільнот ({@link CommunityDiversifier}).
     */
    private List<ScoredPost> computeScoredFeed(Long currentUserId, int limit, double lambda) {
        List<ScoredPost> ranked = rankByRelevance(currentUserId);
        List<ScoredPost> feed;
        if (lambda >= 1.0 || ranked.size() <= 1) {
            feed = new ArrayList<>(ranked.subList(0, Math.min(limit, ranked.size())));
        } else {
            List<ScoredPost> pool = mmrPool(ranked, limit);
            List<Integer> order = MmrReranker.rerank(normalizedRelevance(pool), similarityMatrix(pool), limit, lambda);
            feed = order.stream().map(pool::get).collect(Collectors.toList());
        }
        double outsideShare = weightsService.current().outsideShare();
        return outsideShare > 0 ? withOtherCommunities(currentUserId, ranked, feed, limit, outsideShare) : feed;
    }

    /**
     * Частина позицій стрічки віддається найрелевантнішим постам з інших спільнот Louvain.
     * Якщо спільноти ще не визначені, користувач не має спільноти або Neo4j недоступний — стрічка без змін.
     */
    private List<ScoredPost> withOtherCommunities(Long currentUserId, List<ScoredPost> ranked, List<ScoredPost> feed,
                                                  int limit, double share) {
        Map<Long, Long> labels;
        try {
            labels = communityGraph.labels(false);
        } catch (RuntimeException e) {
            log.warn("Спільноти недоступні, стрічка без розбавлення: {}", e.getMessage());
            return feed;
        }
        Long own = labels.get(currentUserId);
        if (own == null) {
            return feed;
        }
        Predicate<ScoredPost> outside = p -> !own.equals(labels.get(p.post().getUser().getUserId()));
        List<ScoredPost> others = ranked.stream().filter(outside).collect(Collectors.toList());
        return CommunityDiversifier.interleave(feed, others, outside, p -> p.post().getPostId(), limit, share)
                .stream()
                .map(p -> outside.test(p) ? p.fromOtherCommunity() : p)
                .collect(Collectors.toList());
    }

    /**
     * Оцінки нейромережі ранжування, якщо адміністратор увімкнув її для стрічки.
     * null — нейромережу вимкнено, модель не навчена або сервіс недоступний: тоді працює формула.
     * Причини показу й далі пояснюються внесками складових формули, бо мережа отримує ті самі ознаки.
     */
    private double[] neuralScores(List<CandidateScores> list) {
        if (!neuralRanker.isFeedEnabled() || list.isEmpty()) {
            return null;
        }
        List<double[]> rows = new ArrayList<>(list.size());
        for (CandidateScores c : list) {
            rows.add(NeuralRankerService.features(
                    new double[]{c.popularity(), c.itemCf(), c.graphSim(), c.semantic(), c.recency()}, c.followed()));
        }
        return neuralRanker.score(rows);
    }

    /** Усі кандидати, відсортовані за гібридною оцінкою (3.1) — від найрелевантнішого. */
    private List<ScoredPost> rankByRelevance(Long currentUserId) {
        Weights weights = weightsService.current();    // один знімок ваг на весь запит
        List<ScoredPost> scored = new ArrayList<>();

        Candidates candidates = candidates(currentUserId, null, true);
        double[] neural = neuralScores(candidates.scores());   // null — стрічку впорядковує формула
        for (int n = 0; n < candidates.scores().size(); n++) {
            CandidateScores c = candidates.scores().get(n);
            double totalScore = neural != null ? neural[n] : c.total(weights);
            double followedBonus = c.followed() ? weights.followedBonus() : 0.0;
            double[] contributions = {
                    weights.popularity() * c.popularity(), weights.itemCf() * c.itemCf(),
                    weights.graphSim() * c.graphSim(), weights.semantic() * c.semantic(),
                    weights.recency() * c.recency()};

            ScoreBreakdown breakdown = new ScoreBreakdown(
                    c.likesInWindow(), c.popularity(), c.itemCf(), c.graphSim(), c.semantic(),
                    c.recency(), c.postAgeHours(), c.followed(), followedBonus, totalScore);

            if (log.isDebugEnabled()) {
                log.debug(String.format(
                        "[feed uid=%d] post=%d author=%s likes=%d pop=%.3f itemCf=%.3f graphSim=%.3f semantic=%.3f rec=%.3f(%dh) followed=%b TOTAL=%.3f",
                        currentUserId, c.postId(), c.post().getUser().getUsername(),
                        c.likesInWindow(), c.popularity(), c.itemCf(), c.graphSim(), c.semantic(),
                        c.recency(), c.postAgeHours(), c.followed(), totalScore));
            }

            FeedReasons.Explanation explanation = FeedReasons.explain(contributions, followedBonus, false,
                    candidates.semanticFromInterests());
            scored.add(new ScoredPost(c.post(), totalScore, breakdown, false, explanation));
        }

        return scored.stream()
                .sorted(Comparator.comparingDouble(ScoredPost::score).reversed())
                .collect(Collectors.toList());
    }
    // ===== MMR =====

    /** Результат MMR-експерименту для одного λ. */
    public record MmrExperimentRow(double lambda, double intraListDiversity, double relevanceRetained,
                                   int distinctTags, int distinctAuthors, List<Long> postIds) {
    }

    /**
     * Порівняння стрічки користувача при різних λ на одному й тому самому наборі кандидатів:
     * intraListDiversity — наскільки різні за змістом пости у видачі (0..1, більше — різноманітніше);
     * relevanceRetained — частка релевантності, що лишилась від чистого ранжування (λ = 1 дає 1.0);
     * distinctTags / distinctAuthors — скільки різних тем і авторів потрапило у видачу.
     */
    @Transactional(readOnly = true)
    public List<MmrExperimentRow> runMmrExperiment(Long currentUserId, int limit, List<Double> lambdas) {
        List<ScoredPost> pool = mmrPool(rankByRelevance(currentUserId), limit);
        if (pool.isEmpty()) {
            return List.of();
        }
        double[] relevance = normalizedRelevance(pool);
        double[][] similarity = similarityMatrix(pool);

        double bestPossible = 0;   // кандидати вже відсортовані, тож перші limit — максимум релевантності
        for (int i = 0; i < Math.min(limit, pool.size()); i++) {
            bestPossible += relevance[i];
        }

        List<MmrExperimentRow> rows = new ArrayList<>();
        for (double lambda : lambdas) {
            List<Integer> order = MmrReranker.rerank(relevance, similarity, limit, lambda);
            double kept = 0;
            Set<String> tags = new HashSet<>();
            Set<Long> authors = new HashSet<>();
            List<Long> postIds = new ArrayList<>();
            for (int i : order) {
                Post post = pool.get(i).post();
                kept += relevance[i];
                tags.addAll(tagNames(post));
                authors.add(post.getUser().getUserId());
                postIds.add(post.getPostId());
            }
            rows.add(new MmrExperimentRow(lambda, MmrReranker.intraListDiversity(order, similarity),
                    bestPossible > 0 ? kept / bestPossible : 0.0, tags.size(), authors.size(), postIds));
        }
        return rows;
    }

    private static List<ScoredPost> mmrPool(List<ScoredPost> ranked, int limit) {
        return ranked.subList(0, Math.min(ranked.size(), limit * MMR_POOL_FACTOR));
    }

    /** Оцінки (3.1) у [0, 1] відносно найкращого кандидата — щоб їх можна було порівнювати зі схожістю. */
    private static double[] normalizedRelevance(List<ScoredPost> pool) {
        double max = pool.stream().mapToDouble(ScoredPost::score).max().orElse(0);
        return pool.stream().mapToDouble(p -> max > 0 ? Math.max(p.score(), 0) / max : 0).toArray();
    }

    private double[][] similarityMatrix(List<ScoredPost> pool) {
        return postEmbeddingRepository.findPairwiseSimilarity(
                pool.stream().map(p -> p.post().getPostId()).collect(Collectors.toList()));
    }

    /**
     * Обчислює нормалізовані оцінки компонентів для всіх кандидатів користувача.
     *
     * @param allowedPostIds якщо не null — кандидати й оцінки обмежуються цими постами
     *                       (потрібно лише для експериментів; у стрічці передається null)
     */
    @Transactional(readOnly = true)
    public List<CandidateScores> computeCandidateScores(Long currentUserId, Set<Long> allowedPostIds) {
        // обрані теми (холодний старт) — лише для справжньої стрічки, не для експериментів з allowedPostIds
        return candidates(currentUserId, allowedPostIds, allowedPostIds == null).scores();
    }

    /**
     * @param semanticFromInterests у людини ще немає власних реакцій, тож «схожість тексту» рахувалась
     *                              відносно постів обраних нею тем
     */
    private record Candidates(List<CandidateScores> scores, boolean semanticFromInterests) {
    }

    private Candidates candidates(Long currentUserId, Set<Long> allowedPostIds, boolean useInterests) {
        User currentUser = userRepository.findById(currentUserId)
                .orElseThrow(() -> new NotFoundException("User not found: " + currentUserId));

        LocalDateTime since = LocalDateTime.now().minusDays(POPULARITY_WINDOW_DAYS);

        Map<Long, Long> popularityByPostId = new HashMap<>();
        for (Object[] row : postLikeRepository.countLikesSince(since)) {
            popularityByPostId.put((Long) row[0], (Long) row[1]);
        }

        Map<Long, Double> itemCfScoreByPostId = new HashMap<>(computeItemBasedScores(currentUser));
        Map<Long, Double> graphSimScoreByPostId = new HashMap<>(computeGraphSimilarityScores(currentUserId, currentUser));

        if (allowedPostIds != null) {
            popularityByPostId.keySet().retainAll(allowedPostIds);
            itemCfScoreByPostId.keySet().retainAll(allowedPostIds);
            graphSimScoreByPostId.keySet().retainAll(allowedPostIds);
        }

        Set<Long> followedUserIds = followersRepository.findByFollower(currentUser).stream()
                .map(f -> f.getFollowing().getUserId())
                .collect(Collectors.toSet());

        // Персональні кандидати: поведінкові збіги, графова подібність, пости підписок
        Set<Long> personalPostIds = new HashSet<>();
        personalPostIds.addAll(itemCfScoreByPostId.keySet());
        personalPostIds.addAll(graphSimScoreByPostId.keySet());

        if (!followedUserIds.isEmpty()) {
            List<User> followed = userRepository.findAllById(followedUserIds);
            postRepository.findByUserInOrderByCreatedDateDesc(followed)
                    .forEach(p -> personalPostIds.add(p.getPostId()));
        }

        if (allowedPostIds != null) {
            personalPostIds.retainAll(allowedPostIds);
        }

        // Популярні за тиждень потрапляють у кандидати завжди
        Set<Long> candidatePostIds = new HashSet<>(popularityByPostId.keySet());
        candidatePostIds.addAll(personalPostIds);

        // Холодний старт: персональних сигналів немає — додаємо 50 найновіших публікацій
        if (personalPostIds.isEmpty()) {
            postRepository.findTop50ByOrderByCreatedDateDesc()
                    .forEach(p -> candidatePostIds.add(p.getPostId()));
        }

        // Обрані при першому вході теми: їхні найновіші пости завжди серед кандидатів
        List<String> interests = useInterests ? interestRepository.findTagNames(currentUserId) : List.of();
        if (!interests.isEmpty()) {
            candidatePostIds.addAll(
                    interestRepository.recentPostIdsWithTags(currentUserId, interests, INTEREST_CANDIDATES));
        }

        if (allowedPostIds != null) {
            candidatePostIds.retainAll(allowedPostIds);
        }

        List<Post> candidates = postRepository.findAllById(candidatePostIds);

        // «Схожість тексту» — відносно постів, на які людина реагувала; якщо таких ще немає,
        // а теми обрано — відносно найвподобаніших постів цих тем
        List<Long> seedPostIds = reactedPostIds(currentUser);
        boolean semanticFromInterests = false;
        if (seedPostIds.isEmpty() && !interests.isEmpty()) {
            seedPostIds = interestRepository.topLikedPostIdsWithTags(currentUserId, interests, INTEREST_SEEDS);
            semanticFromInterests = !seedPostIds.isEmpty();
        }
        Map<Long, Double> semanticScoreByPostId = computeSemanticScores(seedPostIds, candidates);

        double maxPopularity = popularityByPostId.values().stream().mapToLong(Long::longValue).max().orElse(1L);
        double maxItemCf = itemCfScoreByPostId.values().stream().mapToDouble(Double::doubleValue).max().orElse(1.0);
        double maxGraphSim = graphSimScoreByPostId.values().stream().mapToDouble(Double::doubleValue).max().orElse(1.0);
        double maxSemantic = semanticScoreByPostId.values().stream().mapToDouble(Double::doubleValue).max().orElse(1.0);

        List<CandidateScores> result = new ArrayList<>(candidates.size());
        LocalDateTime now = LocalDateTime.now();

        for (Post post : candidates) {
            long likesInWindow = popularityByPostId.getOrDefault(post.getPostId(), 0L);
            double popularityScore = maxPopularity > 0 ? likesInWindow / maxPopularity : 0.0;

            double rawItemCf = itemCfScoreByPostId.getOrDefault(post.getPostId(), 0.0);
            double itemCfScore = maxItemCf > 0 ? rawItemCf / maxItemCf : 0.0;

            double rawGraphSim = graphSimScoreByPostId.getOrDefault(post.getPostId(), 0.0);
            double graphSimScore = maxGraphSim > 0 ? rawGraphSim / maxGraphSim : 0.0;

            double rawSemantic = semanticScoreByPostId.getOrDefault(post.getPostId(), 0.0);
            double semanticScore = maxSemantic > 0 ? rawSemantic / maxSemantic : 0.0;

            boolean isFollowed = followedUserIds.contains(post.getUser().getUserId());

            long hoursOld = Duration.between(post.getCreatedDate(), now).toHours();
            double recencyScore = recencyScore(hoursOld);

            result.add(new CandidateScores(
                    post, post.getPostId(), post.getUser().getUserId(), likesInWindow,
                    popularityScore, itemCfScore, graphSimScore, semanticScore,
                    recencyScore, hoursOld, isFollowed));
        }

        return new Candidates(result, semanticFromInterests);
    }

    /**
     * Свіжість R = 1 / (1 + t / 24), де t — вік поста в годинах:
     * щойно створений пост має 1, добовий — 0,5, тижневий — 0,125.
     */
    static double recencyScore(long hoursOld) {
        return 1.0 / (1.0 + hoursOld / 24.0);
    }

    /** Пости, які людина вподобала або коментувала. */
    private List<Long> reactedPostIds(User currentUser) {
        List<Long> seedPostIds = new ArrayList<>();
        postLikeRepository.findByUser(currentUser).forEach(l -> seedPostIds.add(l.getPost().getPostId()));
        commentRepository.findByUser(currentUser).forEach(c -> seedPostIds.add(c.getPost().getPostId()));
        return seedPostIds;
    }

    private Map<Long, Double> computeSemanticScores(List<Long> seedPostIds, List<Post> candidates) {
        if (seedPostIds.isEmpty() || candidates.isEmpty()) {
            return Map.of();
        }

        List<Long> candidateIds = candidates.stream().map(Post::getPostId).collect(Collectors.toList());
        return postEmbeddingRepository.findAverageSemanticSimilarity(candidateIds, seedPostIds);
    }

    private Map<Long, Double> computeGraphSimilarityScores(Long currentUserId, User currentUser) {
        List<SimilarUserDto> similarUsers;
        try {
            similarUsers = userSimilarityService.getSimilarUsers(currentUserId, SIMILAR_USERS_TOP_N, false);
        } catch (ApiException | IllegalArgumentException e) {
            log.debug("[feed uid={}] graph similarity skipped: {}", currentUserId, e.getMessage());
            return Map.of();
        }

        if (similarUsers.isEmpty()) {
            return Map.of();
        }

        Map<Long, Double> similarityByUserId = new HashMap<>();
        for (SimilarUserDto entry : similarUsers) {
            similarityByUserId.put(entry.userId(), entry.similarityScore());
        }

        List<User> similarUserEntities = userRepository.findAllById(similarityByUserId.keySet());
        Map<Long, Double> scoreByPostId = new HashMap<>();

        for (PostLike like : postLikeRepository.findByUserIn(similarUserEntities)) {
            Long postId = like.getPost().getPostId();
            double similarity = similarityByUserId.getOrDefault(like.getUser().getUserId(), 0.0);
            scoreByPostId.merge(postId, similarity * LIKE_REACTION_WEIGHT, Double::sum);
        }
        for (Comment comment : commentRepository.findByUserIn(similarUserEntities)) {
            Long postId = comment.getPost().getPostId();
            double similarity = similarityByUserId.getOrDefault(comment.getUser().getUserId(), 0.0);
            scoreByPostId.merge(postId, similarity * COMMENT_REACTION_WEIGHT, Double::sum);
        }

        return scoreByPostId;
    }

    private Map<Long, Double> computeItemBasedScores(User currentUser) {
        Map<Long, Double> myReactionWeightByPostId = new HashMap<>();
        for (PostLike like : postLikeRepository.findByUser(currentUser)) {
            myReactionWeightByPostId.merge(like.getPost().getPostId(), LIKE_REACTION_WEIGHT, Double::sum);
        }
        for (Comment comment : commentRepository.findByUser(currentUser)) {
            myReactionWeightByPostId.merge(comment.getPost().getPostId(), COMMENT_REACTION_WEIGHT, Double::sum);
        }

        if (myReactionWeightByPostId.isEmpty()) {
            return Map.of();
        }

        Set<Long> seedPostIds = myReactionWeightByPostId.keySet();
        List<Post> seedPosts = postRepository.findAllById(seedPostIds);

        Map<Long, Double> coReactorTrust = new HashMap<>();

        for (PostLike like : postLikeRepository.findByPostIn(seedPosts)) {
            Long reactorId = like.getUser().getUserId();
            if (reactorId.equals(currentUser.getUserId())) continue;
            double mySeedWeight = myReactionWeightByPostId.getOrDefault(like.getPost().getPostId(), 0.0);
            coReactorTrust.merge(reactorId, mySeedWeight * LIKE_REACTION_WEIGHT, Double::sum);
        }
        for (Comment comment : commentRepository.findByPostIn(seedPosts)) {
            Long reactorId = comment.getUser().getUserId();
            if (reactorId.equals(currentUser.getUserId())) continue;
            double mySeedWeight = myReactionWeightByPostId.getOrDefault(comment.getPost().getPostId(), 0.0);
            coReactorTrust.merge(reactorId, mySeedWeight * COMMENT_REACTION_WEIGHT, Double::sum);
        }

        if (coReactorTrust.isEmpty()) {
            return Map.of();
        }

        Set<Long> topCoReactorIds = coReactorTrust.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .limit(MAX_CO_REACTORS)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());

        List<User> coReactorUsers = userRepository.findAllById(topCoReactorIds);
        Map<Long, Double> candidateScore = new HashMap<>();

        for (PostLike like : postLikeRepository.findByUserIn(coReactorUsers)) {
            Long postId = like.getPost().getPostId();
            if (seedPostIds.contains(postId)) continue;
            double trust = coReactorTrust.getOrDefault(like.getUser().getUserId(), 0.0);
            candidateScore.merge(postId, trust * LIKE_REACTION_WEIGHT, Double::sum);
        }
        for (Comment comment : commentRepository.findByUserIn(coReactorUsers)) {
            Long postId = comment.getPost().getPostId();
            if (seedPostIds.contains(postId)) continue;
            double trust = coReactorTrust.getOrDefault(comment.getUser().getUserId(), 0.0);
            candidateScore.merge(postId, trust * COMMENT_REACTION_WEIGHT, Double::sum);
        }

        return candidateScore;
    }

    private RecommendationDto toDebugDto(ScoredPost sp) {
        Post post = sp.post();
        ScoreBreakdown b = sp.breakdown();
        return new RecommendationDto(
                post.getPostId(),
                post.getUser().getUsername(),
                post.getLabel(),
                post.getText(),
                post.getCreatedDate(),
                tagNames(post),
                b.likesInWindow(), b.popularityScore(), b.itemCfScore(), b.graphSimScore(),
                b.semanticScore(), b.recencyScore(), b.postAgeHours(), b.followed(),
                b.followedBonus(), b.totalScore()
        );
    }

    private List<String> tagNames(Post post) {
        return post.getTags().stream().map(Tag::getName).collect(Collectors.toList());
    }

    /**
     * @param otherCommunity пост автора з іншої спільноти, а стрічка розбавляється такими постами
     * @param explanation    «чому мені це показано»
     */
    private record ScoredPost(Post post, double score, ScoreBreakdown breakdown,
                              boolean otherCommunity, FeedReasons.Explanation explanation) {
        ScoredPost fromOtherCommunity() {
            return new ScoredPost(post, score, breakdown, true,
                    new FeedReasons.Explanation(FeedReasons.OTHER_COMMUNITY, explanation.details()));
        }
    }

    private record ScoreBreakdown(long likesInWindow, double popularityScore, double itemCfScore,
                                  double graphSimScore, double semanticScore, double recencyScore,
                                  long postAgeHours, boolean followed, double followedBonus,
                                  double totalScore) {}
}