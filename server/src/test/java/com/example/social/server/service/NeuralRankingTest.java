package com.example.social.server.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Чиста частина нейромережевого ранжування: ознаки кандидатів і оцінка якості за довільними балами. */
class NeuralRankingTest {

    /** 4 кандидати; релевантний — кандидат 2. */
    private static WeightSearch.UserCase userCase() {
        double[][] scores = {
                {0.9, 0.1, 0.2, 0.3, 0.4},
                {0.8, 0.0, 0.0, 0.0, 0.0},
                {0.1, 0.5, 0.6, 0.7, 0.8},
                {0.0, 0.0, 0.0, 0.0, 0.0}};
        boolean[] followed = {false, true, false, false};
        boolean[] relevant = {false, false, true, false};
        return new WeightSearch.UserCase(1, scores, followed, relevant, 1, new double[4]);
    }

    @Test
    void featuresAreFiveComponentsPlusFollowed() {
        assertEquals(6, NeuralRankerService.FEATURES.size());
        double[] f = NeuralRankerService.features(new double[]{0.1, 0.2, 0.3, 0.4, 0.5}, true);
        assertArrayEquals(new double[]{0.1, 0.2, 0.3, 0.4, 0.5, 1.0}, f, 1e-12);
        assertEquals(0.0, NeuralRankerService.features(new double[5], false)[5]);
    }

    @Test
    void featuresOfUserCaseKeepCandidateOrder() {
        List<double[]> rows = NeuralRankerService.features(userCase());
        assertEquals(4, rows.size());
        assertEquals(1.0, rows.get(1)[5]);
        assertEquals(0.7, rows.get(2)[3], 1e-12);
    }

    @Test
    void relevantOnTopGivesPerfectNdcg() {
        RankingMetrics.Metrics m = WeightSearch.evaluateScores(userCase(), new double[]{0.2, 0.1, 0.9, 0.0}, 3);
        assertEquals(1.0, m.ndcg(), 1e-12);
    }

    @Test
    void scoresMatchFormulaWhenTheyAreTheFormula() {
        double[] w = {0.1, 0.3, 0.35, 0.15, 0.1};
        WeightSearch.UserCase uc = userCase();
        double[] total = new double[uc.size()];
        for (int i = 0; i < uc.size(); i++) {
            for (int j = 0; j < WeightSearch.COMPONENTS; j++) {
                total[i] += w[j] * uc.scores()[i][j];
            }
            total[i] += uc.followed()[i] ? 0.3 : 0.0;
        }
        assertEquals(WeightSearch.evaluate(uc, w, 0.3, 3), WeightSearch.evaluateScores(uc, total, 3));
    }

    @Test
    void wrongNumberOfScoresIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> WeightSearch.evaluateScores(userCase(), new double[]{1, 2}, 3));
    }
}