package com.example.social.server.service;

import com.example.social.server.repository.PostEmbeddingRepository.Neighbour;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Пошук «за змістом» як поєднання двох сигналів (гібридний пошук): косинусна схожість вектора запиту
 * з вектором поста плюс бонус, якщо в заголовку чи тексті поста є сам запит.
 *
 * <p>Навіщо бонус: моделі речень погано розміщують у просторі векторів запит з одного-двох слів —
 * короткий «Борщ» виявляється близьким до будь-якого короткого поста («Тест 3. Ще одна перевірка»),
 * а пост «Борщ за бабусиним рецептом» з довгим описом — лише на третьому місці. Пряма згадка запиту
 * піднімає такі пости, а для запитів-фраз без спільних слів («де смачно поїсти») усе вирішує вектор.
 */
public final class HybridSearch {

    /** Скільки додається до схожості, якщо пост містить запит дослівно. */
    public static final double KEYWORD_BONUS = 0.3;

    private HybridSearch() {
    }

    /**
     * @param similarity     пост → косинусна схожість із запитом (для всіх кандидатів)
     * @param keywordMatches пости, що містять запит у заголовку чи тексті
     * @param minSimilarity  пости без збігу слів і з меншою схожістю відкидаються
     * @return до limit постів від найкращої загальної оцінки; у Neighbour — справжня схожість (без бонусу)
     */
    public static List<Neighbour> rank(Map<Long, Double> similarity, Set<Long> keywordMatches,
                                       double minSimilarity, int limit) {
        List<Neighbour> result = new ArrayList<>();
        similarity.forEach((post, sim) -> {
            if (keywordMatches.contains(post) || sim >= minSimilarity) {
                result.add(new Neighbour(post, sim));
            }
        });
        result.sort(Comparator.comparingDouble((Neighbour n) -> -score(n, keywordMatches))
                .thenComparingLong(Neighbour::postId));
        return result.size() > limit ? new ArrayList<>(result.subList(0, limit)) : result;
    }

    static double score(Neighbour n, Set<Long> keywordMatches) {
        return n.similarity() + (keywordMatches.contains(n.postId()) ? KEYWORD_BONUS : 0.0);
    }
}