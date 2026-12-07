package com.example.social.server.controller;

import com.example.social.server.security.AuthenticatedUser;
import com.example.social.server.service.NeuralRankerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Нейромережа ранжування стрічки: стан моделі та перемикач «формула / нейромережа» для живої стрічки.
 * Модель навчається під час експерименту з вагами (POST /api/dev/validation/recommendation-weights).
 * Доступ лише для адміністратора (шлях /api/admin/**, див. SecurityConfig).
 */
@RestController
@RequestMapping("/api/admin/neural-ranker")
public class NeuralRankerController {

    private static final Logger log = LoggerFactory.getLogger(NeuralRankerController.class);

    private final NeuralRankerService neuralRanker;

    public NeuralRankerController(NeuralRankerService neuralRanker) {
        this.neuralRanker = neuralRanker;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(status(neuralRanker.info()));
    }

    /** Тіло: {"enabled": true} — упорядковувати стрічку нейромережею; false — формулою. */
    @PutMapping
    public ResponseEntity<Map<String, Object>> setEnabled(@AuthenticationPrincipal AuthenticatedUser admin,
                                                          @RequestBody Map<String, Boolean> body) {
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
        Map<String, Object> info = neuralRanker.info();
        if (enabled && !Boolean.TRUE.equals(info.get("trained"))) {
            Map<String, Object> error = status(info);
            error.put("error", "Нейромережу ще не навчено: спершу запустіть експеримент з вагами стрічки");
            return ResponseEntity.status(409).body(error);
        }
        neuralRanker.setFeedEnabled(enabled);
        log.info("Адміністратор {} {} нейромережу ранжування стрічки",
                admin == null ? "?" : admin.getUsername(), enabled ? "увімкнув" : "вимкнув");
        return ResponseEntity.ok(status(info));
    }

    private Map<String, Object> status(Map<String, Object> info) {
        Map<String, Object> result = new LinkedHashMap<>(info);
        result.put("feedEnabled", neuralRanker.isFeedEnabled());
        return result;
    }
}