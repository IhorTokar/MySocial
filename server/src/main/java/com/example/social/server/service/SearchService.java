package com.example.social.server.service;

import com.example.social.server.entity.Post;
import com.example.social.server.entity.User;
import com.example.social.server.repository.FollowersRepository;
import com.example.social.server.repository.PostEmbeddingRepository;
import com.example.social.server.repository.PostRepository;
import com.example.social.server.repository.UserRepository;
import com.example.social.shared.dto.PostResponseDto;
import com.example.social.shared.dto.SearchResultDto;
import com.example.social.shared.dto.UserSummaryDto;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class SearchService {

    private static final int MIN_QUERY_LENGTH = 2;
    private static final int USER_LIMIT = 20;
    private static final int POST_LIMIT = 30;
    /**
     * Пошук за змістом показує лише пости з косинусною схожістю не нижче цього порогу:
     * інакше на будь-який запит знаходилися б 30 «найменш далеких», навіть зовсім не пов'язаних постів.
     */
    static final double MIN_SEMANTIC_SIMILARITY = 0.35;

    private final UserRepository userRepository;
    private final PostRepository postRepository;
    private final FollowersRepository followersRepository;
    private final PostService postService;
    private final EmbeddingApiService embeddingApiService;
    private final PostEmbeddingRepository postEmbeddingRepository;

    public SearchService(UserRepository userRepository,
                         PostRepository postRepository,
                         FollowersRepository followersRepository,
                         PostService postService,
                         EmbeddingApiService embeddingApiService,
                         PostEmbeddingRepository postEmbeddingRepository) {
        this.userRepository = userRepository;
        this.postRepository = postRepository;
        this.followersRepository = followersRepository;
        this.postService = postService;
        this.embeddingApiService = embeddingApiService;
        this.postEmbeddingRepository = postEmbeddingRepository;
    }

    @Transactional(readOnly = true)
    public SearchResultDto search(String rawQuery, Long currentUserId) {
        return search(rawQuery, currentUserId, false);
    }

    /**
     * @param semantic пости шукати за змістом: запит перетворюється на вектор тим самим NLP-сервісом,
     *                 що й тексти постів, і знаходяться найближчі за косинусною схожістю (pgvector).
     *                 Людей і #теги завжди шукаємо за словами.
     */
    @Transactional(readOnly = true)
    public SearchResultDto search(String rawQuery, Long currentUserId, boolean semantic) {
        String query = rawQuery == null ? "" : rawQuery.trim();
        if (query.length() < MIN_QUERY_LENGTH) {
            return new SearchResultDto(List.of(), List.of());
        }

        boolean isTagSearch = query.startsWith("#");
        String normalizedQuery = isTagSearch ? query.substring(1).trim() : query;

        if (normalizedQuery.length() < MIN_QUERY_LENGTH) {
            return new SearchResultDto(List.of(), List.of());
        }

        List<User> foundUsers = isTagSearch
                ? List.of() // пошук за тегом стосується лише постів, юзерів не шукаємо
                : userRepository.findTop20ByUsernameContainingIgnoreCaseOrDisplayNameContainingIgnoreCase(
                normalizedQuery, normalizedQuery);

        User currentUser = currentUserId != null ? userRepository.findById(currentUserId).orElse(null) : null;

        List<UserSummaryDto> userDtos = foundUsers.stream()
                .limit(USER_LIMIT)
                .map(u -> new UserSummaryDto(
                        u.getUserId(),
                        u.getUsername(),
                        u.getDisplayName(),
                        u.getUserAvatarUrl(),
                        currentUser != null && !currentUser.getUserId().equals(u.getUserId())
                                && followersRepository.existsByFollowerAndFollowing(currentUser, u)
                ))
                .collect(Collectors.toList());

        if (semantic && !isTagSearch) {
            List<Double> vector = embeddingApiService.embed(normalizedQuery);
            if (vector != null) {
                return new SearchResultDto(userDtos, semanticPosts(vector, normalizedQuery, currentUserId),
                        SearchResultDto.MODE_SEMANTIC);
            }
        }

        List<Post> foundPosts = isTagSearch
                ? postRepository.searchPostsByTag(normalizedQuery, PageRequest.of(0, POST_LIMIT))
                : postRepository.searchPostsByText(normalizedQuery, PageRequest.of(0, POST_LIMIT));

        List<PostResponseDto> postDtos = postService.toDtos(foundPosts, currentUserId);

        // просили за змістом, але NLP-сервіс не відповів — показуємо звичайний пошук і кажемо про це
        String mode = semantic && !isTagSearch ? SearchResultDto.MODE_SEMANTIC_UNAVAILABLE : SearchResultDto.MODE_TEXT;
        return new SearchResultDto(userDtos, postDtos, mode);
    }

    /**
     * Гібридний пошук ({@link HybridSearch}): найближчі за вектором пости і пости, що містять запит
     * дослівно, впорядковані за схожістю з бонусом за збіг слів; у кожного — matchScore (косинусна схожість).
     */
    private List<PostResponseDto> semanticPosts(List<Double> vector, String query, Long currentUserId) {
        Map<Long, Double> similarity = new HashMap<>();
        postEmbeddingRepository.findNearest(vector, POST_LIMIT, MIN_SEMANTIC_SIMILARITY)
                .forEach(n -> similarity.put(n.postId(), n.similarity()));
        Set<Long> keywordMatches = new HashSet<>();
        postRepository.searchPostsByText(query, PageRequest.of(0, POST_LIMIT))
                .forEach(p -> keywordMatches.add(p.getPostId()));
        List<Long> missing = keywordMatches.stream().filter(id -> !similarity.containsKey(id)).toList();
        similarity.putAll(postEmbeddingRepository.findSimilarityTo(vector, missing));
        List<PostEmbeddingRepository.Neighbour> ranked =
                HybridSearch.rank(similarity, keywordMatches, MIN_SEMANTIC_SIMILARITY, POST_LIMIT);
        return postService.toDtosWithScores(ranked, currentUserId);
    }
}