package com.example.social.server.service;

import com.example.social.server.repository.PostEmbeddingRepository.Neighbour;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HybridSearchTest {

    @Test
    void wordMatchLiftsPostAboveShortNoise() {
        // «Тест 3» ближчий за вектором (0.72), але пост 3 містить запит — 0.57 + 0.3 = 0.87
        List<Neighbour> r = HybridSearch.rank(Map.of(1L, 0.72, 2L, 0.58, 3L, 0.57), Set.of(3L), 0.35, 10);
        assertEquals(List.of(3L, 1L, 2L), r.stream().map(Neighbour::postId).toList());
        assertEquals(0.57, r.get(0).similarity(), 1e-12, "показується справжня схожість, без бонусу");
    }

    @Test
    void lowSimilarityIsDroppedUnlessWordsMatch() {
        List<Neighbour> r = HybridSearch.rank(Map.of(1L, 0.2, 2L, 0.1), Set.of(2L), 0.35, 10);
        assertEquals(List.of(2L), r.stream().map(Neighbour::postId).toList());
    }

    @Test
    void limitIsRespected() {
        assertEquals(2, HybridSearch.rank(Map.of(1L, 0.9, 2L, 0.8, 3L, 0.7), Set.of(), 0.35, 2).size());
    }
}