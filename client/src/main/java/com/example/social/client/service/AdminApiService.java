package com.example.social.client.service;

import com.example.social.shared.dto.AuditLogEntryDto;
import com.example.social.shared.dto.RecommendationWeightsDto;
import com.example.social.shared.dto.WeightsUpdateRequestDto;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.social.shared.dto.AdminCommentDto;
import com.example.social.shared.dto.AdminPasswordResetDto;
import com.example.social.shared.dto.AdminProfileUpdateDto;
import com.example.social.shared.dto.AdminUserDto;
import com.example.social.shared.dto.BlockUserRequestDto;
import com.example.social.shared.dto.ChangeRoleRequestDto;
import com.example.social.shared.dto.CommunityDetectionResultDto;
import com.example.social.shared.dto.GraphDataDto;
import com.example.social.shared.dto.GraphSyncResultDto;
import com.example.social.shared.dto.EchoSnapshotDetailDto;
import com.example.social.shared.dto.EchoSnapshotDto;
import com.example.social.shared.dto.PasswordResetRequestAdminDto;
import java.util.ArrayList;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * Запити до /api/admin/**. Відповіді читаються одразу в DTO з модуля shared —
 * ті самі класи, що повертає сервер. При помилці кидається AdminApiException
 * з текстом поля "error" з відповіді сервера.
 */
public class AdminApiService {

    /** Для операцій, що перераховують граф і спільноти: можуть тривати до кількох хвилин. */
    private static final Duration LONG_OPERATION = Duration.ofMinutes(3);

    private final ApiClient apiClient;
    private final ObjectMapper mapper;

    public AdminApiService(ApiClient apiClient) {
        this.apiClient = apiClient;
        this.mapper = apiClient.getObjectMapper();
    }

    // ===== Ваги =====

    public RecommendationWeightsDto getWeights() throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/weights"), new TypeReference<RecommendationWeightsDto>() {});
    }

    public RecommendationWeightsDto updateWeights(WeightsUpdateRequestDto request)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.put("/api/admin/weights", request), new TypeReference<RecommendationWeightsDto>() {});
    }

    public List<RecommendationWeightsDto> getWeightsHistory(int limit)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/weights/history?limit=" + limit),
                new TypeReference<List<RecommendationWeightsDto>>() {});
    }

    public RecommendationWeightsDto restoreWeights(long versionId)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/admin/weights/history/" + versionId + "/restore", null),
                new TypeReference<RecommendationWeightsDto>() {});
    }

    // ===== Нейромережа ранжування =====

    /** Стан нейромережі ранжування в NLP-сервісі та чи впорядковує вона зараз стрічку. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NeuralRankerStatus(boolean available, boolean trained, boolean feedEnabled, String trainedAt,
                                     String architecture, Integer epochs, Integer bestEpoch, Integer parameters,
                                     Integer examples, Double validationLoss) {
    }

    public NeuralRankerStatus getNeuralRanker() throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/neural-ranker"), new TypeReference<NeuralRankerStatus>() {});
    }

    /** true — стрічку впорядковує нейромережа, false — формула. */
    public NeuralRankerStatus setNeuralRanker(boolean enabled)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.put("/api/admin/neural-ranker", java.util.Map.of("enabled", enabled)),
                new TypeReference<NeuralRankerStatus>() {});
    }

    // ===== Користувачі =====

    public List<AdminUserDto> searchUsers(String query) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/users?q=" + encode(query)),
                new TypeReference<List<AdminUserDto>>() {});
    }

    public AdminUserDto getUser(long userId) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/users/" + userId), new TypeReference<AdminUserDto>() {});
    }

    public AdminUserDto blockUser(long userId, String reason)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/admin/users/" + userId + "/block", new BlockUserRequestDto(reason)),
                new TypeReference<AdminUserDto>() {});
    }

    public AdminUserDto unblockUser(long userId) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/admin/users/" + userId + "/unblock", null),
                new TypeReference<AdminUserDto>() {});
    }

    public AdminUserDto changeRole(long userId, String role)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.put("/api/admin/users/" + userId + "/role", new ChangeRoleRequestDto(role)),
                new TypeReference<AdminUserDto>() {});
    }

    public AdminUserDto updateProfile(long userId, AdminProfileUpdateDto request)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.patch("/api/admin/users/" + userId + "/profile", request),
                new TypeReference<AdminUserDto>() {});
    }

    public void resetPassword(long userId, String newPassword)
            throws IOException, InterruptedException, AdminApiException {
        ensureSuccess(apiClient.post("/api/admin/users/" + userId + "/password",
                new AdminPasswordResetDto(newPassword)));
    }

    // ===== Пости й коментарі =====

    /** Пост читається тим самим парсером, що й у стрічці (PostResponseDto не має порожнього конструктора). */
    public PostApiService.PostItem getPost(long postId) throws IOException, InterruptedException, AdminApiException {
        ApiClient.ApiResponse response = apiClient.get("/api/admin/posts/" + postId);
        ensureSuccess(response);
        return PostApiService.parsePost(mapper.readTree(response.body()));
    }

    public void deletePost(long postId, String reason) throws IOException, InterruptedException, AdminApiException {
        ensureSuccess(apiClient.delete("/api/admin/posts/" + postId + reasonQuery(reason)));
    }

    public AdminCommentDto getComment(long commentId) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/comments/" + commentId), new TypeReference<AdminCommentDto>() {});
    }

    public void deleteComment(long commentId, String reason)
            throws IOException, InterruptedException, AdminApiException {
        ensureSuccess(apiClient.delete("/api/admin/comments/" + commentId + reasonQuery(reason)));
    }

    // ===== Граф =====

    public GraphDataDto getGraph(boolean leiden) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/graph?leiden=" + leiden), new TypeReference<GraphDataDto>() {});
    }

    /** Розмір і ехо-показник кожної значущої спільноти (для легенди графа). */
    public List<CommunityInfo> getCommunityAnalysis(boolean leiden)
            throws IOException, InterruptedException, AdminApiException {
        ApiClient.ApiResponse response = apiClient.get("/api/graph/communities/analysis?leiden=" + leiden);
        ensureSuccess(response);
        List<CommunityInfo> result = new ArrayList<>();
        for (JsonNode node : mapper.readTree(response.body())) {
            result.add(new CommunityInfo(
                    node.path("community").asLong(),
                    node.path("memberCount").asInt(),
                    node.path("echoChamberScore").asDouble()));
        }
        return result;
    }

    /** Перенести актуальних користувачів і підписки з PostgreSQL у Neo4j. */
    public GraphSyncResultDto syncGraph() throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/graph/sync", null), new TypeReference<GraphSyncResultDto>() {});
    }

    /** Заново знайти спільноти алгоритмом Louvain або Leiden. */
    public CommunityDetectionResultDto detectCommunities(boolean leiden)
            throws IOException, InterruptedException, AdminApiException {
        String path = leiden ? "/api/graph/communities/leiden" : "/api/graph/communities";
        return read(apiClient.post(path, null), new TypeReference<CommunityDetectionResultDto>() {});
    }

    public record CommunityInfo(long community, int memberCount, double echoChamberScore) {
    }

    // ===== Історія ехо-камер =====

    /** Новий знімок: сервер оновлює граф, заново шукає спільноти й зберігає їх показники. */
    public EchoSnapshotDto takeEchoSnapshot(boolean leiden) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/admin/echo-history?leiden=" + leiden, null, LONG_OPERATION),
                new TypeReference<EchoSnapshotDto>() {});
    }

    // ===== Сценарій ехо-камери (для звіту) =====

    /** Результат кроку сценарію — лише поля, потрібні клієнту (решту Jackson пропускає). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScenarioStep(int step, String title, EchoSnapshotDto snapshot,
                               ScenarioGroup groupA, ScenarioGroup groupB) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScenarioGroup(Long community, int members, double echoChamberScore) {
    }

    public ScenarioStep runScenarioStep(int step) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/dev/echo-scenario/" + step, null, LONG_OPERATION),
                new TypeReference<ScenarioStep>() {});
    }

    /** Видалити тестові групи echo_a / echo_b (якщо їх немає — нічого не станеться). */
    public void resetScenario() throws IOException, InterruptedException, AdminApiException {
        ensureSuccess(apiClient.delete("/api/dev/echo-scenario"));
    }

    /** Знімки від найстарішого до найновішого. */
    public List<EchoSnapshotDto> getEchoHistory(boolean leiden, int limit)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/echo-history?leiden=" + leiden + "&limit=" + limit),
                new TypeReference<List<EchoSnapshotDto>>() {});
    }

    public EchoSnapshotDetailDto getEchoSnapshot(long snapshotId)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/echo-history/" + snapshotId),
                new TypeReference<EchoSnapshotDetailDto>() {});
    }

    // ===== Аналіз спільнот: якість виявлення, структура, ролі =====

    /** Структура спільнот: розмір, щільність, провідність, теми, лідери, «мости», матриця підписок. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CommunityStructure(String algorithm, int users, int communities, int singletons, double modularity,
                                     int disconnectedCommunities, double weightedConductance,
                                     List<CommunityDetail> details, List<Person> bridges, Matrix matrix) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CommunityDetail(long community, int size, int internalFollows, int externalFollows,
                                  double density, double conductance, List<String> topTags,
                                  SeedCommunity seedCommunity, List<Person> leaders, List<Person> bridges,
                                  List<String> keywords) {
        /** Ключові слова з текстів постів (TF-IDF); старий сервер їх не надсилає — тоді порожньо. */
        public List<String> keywordsOrEmpty() {
            return keywords == null ? List.of() : keywords;
        }
    }

    /** Спільнота генератора, з якої походить більшість учасників (для згенерованих даних). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SeedCommunity(int community, double share) {
    }

    /**
     * Лідер (pageRank, followers) або «міст» (participation, links, communitiesReached);
     * у «мостів» усієї мережі ще й community. Відсутні поля — null.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Person(long userId, String username, Double pageRank, Integer followers, Double participation,
                         Integer links, Integer communitiesReached, Long community) {
    }

    /** labels — номери спільнот (останній може бути «інші»); follows[i][j] — підписки з i до j. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Matrix(List<String> labels, List<List<Integer>> follows) {
    }

    /** Порівняння знайдених спільнот зі справжніми спільнотами генератора. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CommunityQuality(int users, int trueCommunities, double trueModularity,
                                   List<AlgorithmQuality> algorithms) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AlgorithmQuality(String algorithm, int usersCompared, Double nmi, Double ari, Double purity,
                                   Integer foundCommunities, Double modularity, Integer disconnectedCommunities,
                                   String error) {
    }

    /** @param refresh спершу синхронізувати граф і заново знайти спільноти цим алгоритмом */
    public CommunityStructure getCommunityStructure(boolean leiden, int top, boolean refresh)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/graph/communities/structure?algorithm=" + (leiden ? "leiden" : "louvain")
                        + "&top=" + top + "&refresh=" + refresh, LONG_OPERATION),
                new TypeReference<CommunityStructure>() {});
    }

    /**
     * NMI, ARI, чистота Louvain і Leiden. Сервер відповідає 409, якщо в мережі немає згенерованих
     * користувачів (порівнювати нема з чим).
     */
    public CommunityQuality getCommunityQuality(boolean refresh)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/graph/communities/quality?refresh=" + refresh, LONG_OPERATION),
                new TypeReference<CommunityQuality>() {});
    }

    // ===== Заявки «Забув пароль» =====

    /** @param onlyPending true — лише нові, false — усі (останні 200) */
    public List<PasswordResetRequestAdminDto> getPasswordRequests(boolean onlyPending)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/password-requests?status=" + (onlyPending ? "pending" : "all")),
                new TypeReference<List<PasswordResetRequestAdminDto>>() {});
    }

    public long countPendingPasswordRequests() throws IOException, InterruptedException, AdminApiException {
        ApiClient.ApiResponse response = apiClient.get("/api/admin/password-requests/count");
        ensureSuccess(response);
        return mapper.readTree(response.body()).path("pending").asLong();
    }

    public PasswordResetRequestAdminDto resolvePasswordRequest(long requestId, String newPassword)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/admin/password-requests/" + requestId + "/resolve",
                        new AdminPasswordResetDto(newPassword)),
                new TypeReference<PasswordResetRequestAdminDto>() {});
    }

    public PasswordResetRequestAdminDto rejectPasswordRequest(long requestId)
            throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.post("/api/admin/password-requests/" + requestId + "/reject", null),
                new TypeReference<PasswordResetRequestAdminDto>() {});
    }

    // ===== Журнал =====

    public List<AuditLogEntryDto> getAuditLog(int limit) throws IOException, InterruptedException, AdminApiException {
        return read(apiClient.get("/api/admin/audit?limit=" + limit),
                new TypeReference<List<AuditLogEntryDto>>() {});
    }

    // ===== Спільне =====

    private <T> T read(ApiClient.ApiResponse response, TypeReference<T> type) throws IOException, AdminApiException {
        if (!response.isSuccess()) {
            throw new AdminApiException(response.statusCode(), errorText(response));
        }
        return mapper.readValue(response.body(), type);
    }

    /** Перевірка відповіді без тіла (204 No Content). */
    void ensureSuccess(ApiClient.ApiResponse response) throws AdminApiException {
        if (!response.isSuccess()) {
            throw new AdminApiException(response.statusCode(), errorText(response));
        }
    }

    /** Текст у URL: кирилиця й пробіли кодуються (%D0%...). */
    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String reasonQuery(String reason) {
        return reason == null || reason.isBlank() ? "" : "?reason=" + encode(reason.trim());
    }

    private String errorText(ApiClient.ApiResponse response) {
        try {
            JsonNode node = mapper.readTree(response.body());
            if (node != null && node.hasNonNull("error")) {
                return node.get("error").asText();
            }
        } catch (IOException ignored) {
            // тіло не JSON — покажемо лише код
        }
        return "Помилка сервера (" + response.statusCode() + ")";
    }

    /** Помилка, яку повернув сервер (4xx/5xx), з людським текстом. */
    public static class AdminApiException extends Exception {
        private final int status;

        public AdminApiException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }
}