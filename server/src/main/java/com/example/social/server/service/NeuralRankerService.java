package com.example.social.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Нейромережа ранжування стрічки (learning to rank), що працює в NLP-сервісі на PyTorch.
 *
 * <p>Вхід мережі — ті самі шість ознак кандидата, з яких складається гібридна оцінка
 * ({@link #FEATURES}); вихід — оцінка в (0, 1), за якою впорядковується стрічка.
 * Модель навчається під час офлайн-експерименту ({@link RecommendationWeightExperimentService})
 * на прихованих вподобаннях, а адміністратор може ввімкнути її для живої стрічки замість формули.
 * Якщо сервіс недоступний або модель ще не навчена, стрічка тихо повертається до формули.
 */
@Service
public class NeuralRankerService {

    private static final Logger log = LoggerFactory.getLogger(NeuralRankerService.class);

    /** Порядок ознак — той самий, що й у nlp-service/ranker.py. */
    public static final List<String> FEATURES =
            List.of("popularity", "itemCf", "graphSim", "semantic", "recency", "followed");

    private final RestClient scoreClient;
    private final RestClient trainClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** Чи впорядковувати живу стрічку нейромережею (перемикає адміністратор). */
    private final AtomicBoolean feedEnabled;

    public NeuralRankerService(@Value("${nlp-service.base-url}") String baseUrl,
                               @Value("${recommendation.neural-ranker.enabled:false}") boolean enabled) {
        this.scoreClient = client(baseUrl, 10_000);
        this.trainClient = client(baseUrl, 600_000);   // навчання може тривати кілька хвилин
        this.feedEnabled = new AtomicBoolean(enabled);
    }

    private static RestClient client(String baseUrl, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(readTimeoutMs);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    /** Шість ознак кандидата в порядку {@link #FEATURES}. */
    public static double[] features(double[] componentScores, boolean followed) {
        double[] f = new double[FEATURES.size()];
        System.arraycopy(componentScores, 0, f, 0, WeightSearch.COMPONENTS);
        f[WeightSearch.COMPONENTS] = followed ? 1.0 : 0.0;
        return f;
    }

    public boolean isFeedEnabled() {
        return feedEnabled.get();
    }

    public void setFeedEnabled(boolean enabled) {
        feedEnabled.set(enabled);
    }

    /**
     * Навчити мережу. labels[i] = 1 — допис вподобано; groups[i] — номер користувача.
     *
     * @return звіт про навчання (кількість епох, втрати, архітектура) або null, якщо сервіс недоступний
     */
    public Map<String, Object> train(List<double[]> features, List<Integer> labels, List<Integer> groups, long seed) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("features", features);
        body.put("labels", labels);
        body.put("groups", groups);
        body.put("seed", seed);
        try {
            String raw = trainClient.post().uri("/ranker/train")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(body))
                    .retrieve()
                    .body(String.class);
            return objectMapper.readValue(raw, new TypeReference<>() {
            });
        } catch (Exception e) {
            log.warn("Нейромережу ранжування не вдалося навчити: {}", e.getMessage());
            return null;
        }
    }

    /** Оцінки кандидатів або null, якщо сервіс недоступний чи модель ще не навчена. */
    public double[] score(List<double[]> features) {
        if (features.isEmpty()) {
            return new double[0];
        }
        try {
            String raw = scoreClient.post().uri("/ranker/score")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(Map.of("features", features)))
                    .retrieve()
                    .body(String.class);
            Map<String, List<Double>> parsed = objectMapper.readValue(raw, new TypeReference<>() {
            });
            List<Double> scores = parsed.get("scores");
            if (scores == null || scores.size() != features.size()) {
                return null;
            }
            return scores.stream().mapToDouble(Double::doubleValue).toArray();
        } catch (Exception e) {
            log.debug("Нейромережа ранжування недоступна: {}", e.getMessage());
            return null;
        }
    }

    /** Стан моделі в NLP-сервісі: чи навчена, коли, архітектура, втрати. */
    public Map<String, Object> info() {
        try {
            String raw = scoreClient.get().uri("/ranker/info").retrieve().body(String.class);
            Map<String, Object> info = objectMapper.readValue(raw, new TypeReference<>() {
            });
            info.put("available", true);
            return info;
        } catch (Exception e) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("available", false);
            info.put("trained", false);
            return info;
        }
    }

    /** Ознаки всіх кандидатів одного користувача (рядок на кандидата). */
    public static List<double[]> features(WeightSearch.UserCase uc) {
        List<double[]> rows = new ArrayList<>(uc.size());
        for (int i = 0; i < uc.size(); i++) {
            rows.add(features(uc.scores()[i], uc.followed()[i]));
        }
        return rows;
    }
}