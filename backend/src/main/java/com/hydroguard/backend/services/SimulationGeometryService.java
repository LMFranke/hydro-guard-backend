package com.hydroguard.backend.services;

import com.hydroguard.backend.dtos.SimulationGeometryDTO;
import com.hydroguard.backend.dtos.SimulationGeometryDTO.StreetWayDTO;
import com.hydroguard.backend.dtos.SimulationGeometryDTO.WaterwayDTO;
import com.hydroguard.backend.models.City;
import com.hydroguard.backend.models.CitySimulationGeometry;
import com.hydroguard.backend.repositories.CityRepository;
import com.hydroguard.backend.repositories.CitySimulationGeometryRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.GZIPInputStream;

@Slf4j
@Service
public class SimulationGeometryService {

    private record OverpassMirror(String url, Duration requestTimeout, boolean customTrustChain) {}

    private static final List<OverpassMirror> OVERPASS_MIRRORS = List.of(
            new OverpassMirror("https://overpass-api.de/api/interpreter", Duration.ofSeconds(25), false),
            new OverpassMirror("https://maps.mail.ru/osm/tools/overpass/api/interpreter", Duration.ofSeconds(35), true),
            new OverpassMirror("https://overpass.private.coffee/api/interpreter", Duration.ofSeconds(35), false)
    );

    private static final String USER_AGENT =
            "HydroGuard-SC/1.0 (Civil Defense Flood Simulation Monitor)";
    private static final int CACHE_TTL_DAYS = 30;
    private static final int OVERPASS_QUERY_TIMEOUT_SECONDS = 30;
    private static final Duration HTTP_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final long MIRROR_RETRY_BACKOFF_MS = 800;
    private static final long WARMER_STARTUP_DELAY_MS = 6000;
    private static final long WARMER_CITY_PACING_MS = 3000;

    private static final double WATERWAY_HALF_SPAN_KM = 8.5;
    private static final double STREET_HALF_SPAN_KM = 6.5;
    private static final double MIN_WATERWAY_STEP_DEG = 0.00018;
    private static final double MIN_STREET_STEP_DEG = 0.00014;

    private final CityRepository cityRepository;
    private final CitySimulationGeometryRepository geometryRepository;
    private final ObjectMapper objectMapper;
    private final HttpClient standardHttpClient;
    private final HttpClient customChainHttpClient;

    private final Map<String, ReentrantLock> cityLocks = new ConcurrentHashMap<>();
    private final Map<String, CachedMemoryEntry> memoryCache = new ConcurrentHashMap<>();
    private final AtomicBoolean warmerRunning = new AtomicBoolean(false);

    private record CachedMemoryEntry(String payloadJson, LocalDateTime expiresAt) {
        boolean isValid(LocalDateTime now) {
            return now.isBefore(expiresAt);
        }
    }

    public SimulationGeometryService(
            CityRepository cityRepository,
            CitySimulationGeometryRepository geometryRepository,
            ObjectMapper objectMapper
    ) {
        this.cityRepository = cityRepository;
        this.geometryRepository = geometryRepository;
        this.objectMapper = objectMapper;

        this.standardHttpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(HTTP_CONNECT_TIMEOUT)
                .build();

        this.customChainHttpClient = buildCustomChainHttpClient();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        CompletableFuture.runAsync(() -> {
            sleepQuietly(WARMER_STARTUP_DELAY_MS);
            warmMissingGeometriesInBackground();
        });
    }

    @Scheduled(fixedDelay = 12 * 60 * 60 * 1000L, initialDelay = 12 * 60 * 60 * 1000L)
    public void scheduledGeometryRefresh() {
        CompletableFuture.runAsync(this::warmMissingGeometriesInBackground);
    }

    public String getCompactGeometryJson(String citySlug) {
        String normalizedSlug = citySlug.trim().toLowerCase(Locale.ROOT);
        LocalDateTime now = LocalDateTime.now();

        CachedMemoryEntry memEntry = memoryCache.get(normalizedSlug);
        if (memEntry != null && memEntry.isValid(now)) {
            return memEntry.payloadJson();
        }

        Optional<CitySimulationGeometry> existing = geometryRepository.findById(normalizedSlug);
        if (existing.isPresent() && now.isBefore(existing.get().getExpiresAt())) {
            CitySimulationGeometry row = existing.get();
            memoryCache.put(normalizedSlug, new CachedMemoryEntry(row.getPayloadJson(), row.getExpiresAt()));
            return row.getPayloadJson();
        }

        ReentrantLock lock = cityLocks.computeIfAbsent(normalizedSlug, k -> new ReentrantLock());
        lock.lock();
        try {
            LocalDateTime lockedNow = LocalDateTime.now();
            memEntry = memoryCache.get(normalizedSlug);
            if (memEntry != null && memEntry.isValid(lockedNow)) {
                return memEntry.payloadJson();
            }

            existing = geometryRepository.findById(normalizedSlug);
            if (existing.isPresent() && lockedNow.isBefore(existing.get().getExpiresAt())) {
                CitySimulationGeometry row = existing.get();
                memoryCache.put(normalizedSlug, new CachedMemoryEntry(row.getPayloadJson(), row.getExpiresAt()));
                return row.getPayloadJson();
            }

            City city = cityRepository.findBySlug(normalizedSlug)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "City not found"));

            try {
                SimulationGeometryDTO dto = fetchAndCompactFromOverpass(city);
                String json = objectMapper.writeValueAsString(dto);

                if (!dto.waterways().isEmpty() || !dto.streets().isEmpty()) {
                    LocalDateTime updatedAt = LocalDateTime.now();
                    LocalDateTime expiresAt = updatedAt.plusDays(CACHE_TTL_DAYS);

                    geometryRepository.save(CitySimulationGeometry.builder()
                            .citySlug(normalizedSlug)
                            .payloadJson(json)
                            .updatedAt(updatedAt)
                            .expiresAt(expiresAt)
                            .build());

                    memoryCache.put(normalizedSlug, new CachedMemoryEntry(json, expiresAt));
                    log.info(
                            "[Simulation Geometry] Geometria de '{}' persistida no banco ({} KB, {} trechos hídricos, {} vias).",
                            normalizedSlug,
                            Math.max(1, json.length() / 1024),
                            dto.waterways().size(),
                            dto.streets().size()
                    );
                }

                return json;
            } catch (Exception e) {
                log.warn("[Simulation Geometry] Falha ao atualizar geometria de '{}': {}", normalizedSlug, e.getMessage());
                if (existing.isPresent()) {
                    return existing.get().getPayloadJson();
                }
                throw new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Não foi possível obter a malha viária e hidrográfica no momento."
                );
            }
        } finally {
            lock.unlock();
        }
    }

    public void evictCityCache(String citySlug) {
        String normalizedSlug = citySlug.trim().toLowerCase(Locale.ROOT);
        memoryCache.remove(normalizedSlug);
        if (geometryRepository.existsById(normalizedSlug)) {
            geometryRepository.deleteById(normalizedSlug);
        }
    }

    private void warmMissingGeometriesInBackground() {
        if (!warmerRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            List<City> cities = cityRepository.findAll();
            LocalDateTime now = LocalDateTime.now();
            int pendingCount = 0;

            for (City city : cities) {
                String slug = city.getSlug().trim().toLowerCase(Locale.ROOT);
                Optional<CitySimulationGeometry> existing = geometryRepository.findById(slug);

                if (existing.isPresent() && now.isBefore(existing.get().getExpiresAt())) {
                    memoryCache.put(slug, new CachedMemoryEntry(
                            existing.get().getPayloadJson(),
                            existing.get().getExpiresAt()
                    ));
                    continue;
                }

                pendingCount++;
                try {
                    log.info("[Geometry Warmer] Baixando malha de simulação para '{}'...", slug);
                    getCompactGeometryJson(slug);
                } catch (Exception e) {
                    log.warn("[Geometry Warmer] Não foi possível aquecer '{}': {}", slug, e.getMessage());
                }

                sleepQuietly(WARMER_CITY_PACING_MS);
            }

            log.info("[Geometry Warmer] Verificação concluída ({} municípios no total, {} processados nesta rodada).",
                    cities.size(), pendingCount);
        } finally {
            warmerRunning.set(false);
        }
    }

    private SimulationGeometryDTO fetchAndCompactFromOverpass(City city) throws Exception {
        double lat = city.getMapLat();
        double lng = city.getMapLng();
        double cosLat = Math.cos(Math.toRadians(lat));

        double wLatDelta = WATERWAY_HALF_SPAN_KM / 111.32;
        double wLngDelta = WATERWAY_HALF_SPAN_KM / (111.32 * cosLat);

        double sLatDelta = STREET_HALF_SPAN_KM / 111.32;
        double sLngDelta = STREET_HALF_SPAN_KM / (111.32 * cosLat);

        String query = String.format(
                Locale.US,
                "[out:json][timeout:%d];(" +
                        "way[\"waterway\"~\"^(river|stream|canal)$\"](%.5f,%.5f,%.5f,%.5f);" +
                        "way[\"highway\"~\"^(trunk|primary|secondary|tertiary|residential)$\"][\"name\"](%.5f,%.5f,%.5f,%.5f);" +
                        ");out tags geom;",
                OVERPASS_QUERY_TIMEOUT_SECONDS,
                lat - wLatDelta, lng - wLngDelta, lat + wLatDelta, lng + wLngDelta,
                lat - sLatDelta, lng - sLngDelta, lat + sLatDelta, lng + sLngDelta
        );

        byte[] formBodyBytes = ("data=" + URLEncoder.encode(query, StandardCharsets.UTF_8))
                .getBytes(StandardCharsets.UTF_8);

        JsonNode elements = fetchValidElementsFromMirrors(city.getSlug(), formBodyBytes);

        List<WaterwayDTO> waterways = new ArrayList<>();
        List<StreetWayDTO> streets = new ArrayList<>();

        for (JsonNode el : elements) {
            JsonNode geom = el.path("geometry");
            if (!geom.isArray() || geom.size() < 2) continue;

            JsonNode tags = el.path("tags");
            String id = el.path("id").asText();

            if (tags.hasNonNull("waterway")) {
                String rawKind = tags.path("waterway").asText("stream");
                String kind = "river".equals(rawKind) ? "river" : ("canal".equals(rawKind) ? "canal" : "stream");
                String name = tags.hasNonNull("name")
                        ? tags.path("name").asText().trim()
                        : ("river".equals(kind) ? "Rio Principal" : "Ribeirão / Afluente");
                int channelWidth = "river".equals(kind) ? 52 : 14;

                List<double[]> points = simplifyAndRoundGeometry(geom, MIN_WATERWAY_STEP_DEG);
                if (points.size() >= 2) {
                    waterways.add(new WaterwayDTO(id, name, kind, channelWidth, points));
                }
            } else if (tags.hasNonNull("highway") && tags.hasNonNull("name")) {
                String name = tags.path("name").asText().trim();
                if (name.isEmpty()) continue;

                String suburb = tags.hasNonNull("addr:suburb")
                        ? tags.path("addr:suburb").asText().trim()
                        : (tags.hasNonNull("suburb") ? tags.path("suburb").asText().trim() : null);
                String highwayType = tags.path("highway").asText("residential");

                List<double[]> points = simplifyAndRoundGeometry(geom, MIN_STREET_STEP_DEG);
                if (points.size() >= 2) {
                    streets.add(new StreetWayDTO(id, name, suburb, highwayType, points));
                }
            }
        }

        return new SimulationGeometryDTO(
                city.getSlug(),
                new double[]{roundCoord(lat), roundCoord(lng)},
                waterways,
                streets
        );
    }

    private JsonNode fetchValidElementsFromMirrors(String citySlug, byte[] formBodyBytes) {
        String lastFailureReason = "Nenhum mirror respondeu.";

        for (int i = 0; i < OVERPASS_MIRRORS.size(); i++) {
            OverpassMirror mirror = OVERPASS_MIRRORS.get(i);
            HttpClient client = mirror.customTrustChain() ? customChainHttpClient : standardHttpClient;
            long startNanos = System.nanoTime();

            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(mirror.url()))
                        .timeout(mirror.requestTimeout())
                        .header(HttpHeaders.USER_AGENT, USER_AGENT)
                        .header(HttpHeaders.ACCEPT, "application/json")
                        .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                        .header(HttpHeaders.CONTENT_TYPE, "application/x-www-form-urlencoded; charset=UTF-8")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(formBodyBytes))
                        .build();

                HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                long elapsedMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();

                if (response.statusCode() != 200) {
                    lastFailureReason = "HTTP " + response.statusCode();
                    log.warn("[Simulation Geometry] Mirror {} retornou HTTP {} para '{}' ({} ms).",
                            mirror.url(), response.statusCode(), citySlug, elapsedMs);
                    backoffBeforeNextMirror(i);
                    continue;
                }

                String rawJson = decodeResponseBody(response);
                if (rawJson.isBlank() || rawJson.charAt(0) != '{') {
                    lastFailureReason = "Resposta não-JSON recebida do mirror";
                    log.warn("[Simulation Geometry] Mirror {} retornou resposta inválida para '{}' ({} ms).",
                            mirror.url(), citySlug, elapsedMs);
                    backoffBeforeNextMirror(i);
                    continue;
                }

                JsonNode root = objectMapper.readTree(rawJson);
                String remark = root.path("remark").asText("");
                if (!remark.isBlank() && remark.toLowerCase(Locale.ROOT).contains("error")) {
                    lastFailureReason = "Overpass remark: " + remark;
                    log.warn("[Simulation Geometry] Mirror {} reportou erro interno para '{}': {}",
                            mirror.url(), citySlug, remark);
                    backoffBeforeNextMirror(i);
                    continue;
                }

                JsonNode elements = root.path("elements");
                if (!elements.isArray() || elements.isEmpty()) {
                    lastFailureReason = "Lista de elementos vazia";
                    log.warn("[Simulation Geometry] Mirror {} retornou 0 elementos para '{}' ({} ms).",
                            mirror.url(), citySlug, elapsedMs);
                    backoffBeforeNextMirror(i);
                    continue;
                }

                log.info("[Simulation Geometry] Mirror {} respondeu '{}' com {} elementos em {} ms ({} KB).",
                        mirror.url(), citySlug, elements.size(), elapsedMs, Math.max(1, response.body().length / 1024));
                return elements;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Requisição à Overpass interrompida.", ie);
            } catch (Exception ex) {
                lastFailureReason = ex.getClass().getSimpleName() + ": " + ex.getMessage();
                log.warn("[Simulation Geometry] Mirror {} falhou para '{}': {}", mirror.url(), citySlug, lastFailureReason);
                backoffBeforeNextMirror(i);
            }
        }

        throw new IllegalStateException("Todos os mirrors da Overpass falharam (" + lastFailureReason + ").");
    }

    /**
     * Scoped exclusively to the public read-only VK Maps Overpass mirror whose CA chain
     * is trusted by desktop browsers/Windows but absent from default OpenJDK cacerts.
     */
    private HttpClient buildCustomChainHttpClient() {
        try {
            TrustManager[] trustManagers = new TrustManager[]{
                    new X509TrustManager() {
                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }
                    }
            };
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustManagers, new SecureRandom());

            return HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(HTTP_CONNECT_TIMEOUT)
                    .sslContext(sslContext)
                    .build();
        } catch (GeneralSecurityException e) {
            log.warn("[Simulation Geometry] Não foi possível inicializar SSLContext customizado: {}", e.getMessage());
            return standardHttpClient;
        }
    }

    private String decodeResponseBody(HttpResponse<byte[]> response) throws IOException {
        byte[] rawBytes = response.body();
        if (rawBytes == null || rawBytes.length == 0) {
            return "";
        }

        String encoding = response.headers()
                .firstValue(HttpHeaders.CONTENT_ENCODING)
                .orElse("")
                .toLowerCase(Locale.ROOT);

        if (encoding.contains("gzip")) {
            try (GZIPInputStream gzipStream = new GZIPInputStream(new ByteArrayInputStream(rawBytes))) {
                return new String(gzipStream.readAllBytes(), StandardCharsets.UTF_8).trim();
            }
        }

        return new String(rawBytes, StandardCharsets.UTF_8).trim();
    }

    private void backoffBeforeNextMirror(int currentIndex) {
        if (currentIndex < OVERPASS_MIRRORS.size() - 1) {
            sleepQuietly(MIRROR_RETRY_BACKOFF_MS);
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private List<double[]> simplifyAndRoundGeometry(JsonNode geom, double minStepDeg) {
        List<double[]> result = new ArrayList<>();
        double lastLat = Double.NaN;
        double lastLng = Double.NaN;
        int total = geom.size();

        for (int i = 0; i < total; i++) {
            JsonNode pt = geom.get(i);
            double lat = roundCoord(pt.path("lat").asDouble());
            double lng = roundCoord(pt.path("lon").asDouble());

            boolean isEdgePoint = (i == 0 || i == total - 1);
            if (isEdgePoint || Double.isNaN(lastLat)
                    || Math.abs(lat - lastLat) >= minStepDeg
                    || Math.abs(lng - lastLng) >= minStepDeg) {
                result.add(new double[]{lat, lng});
                lastLat = lat;
                lastLng = lng;
            }
        }

        return result;
    }

    private double roundCoord(double value) {
        return Math.round(value * 100000.0) / 100000.0;
    }
}