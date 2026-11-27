package com.suraksha.suraksha.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Calls the public USGS Earthquake API (https://earthquake.usgs.gov) and returns
 * the latest earthquakes in and around India. No API key is needed.
 *
 * Flow: RestClient fetches the GeoJSON text, Jackson converts it into the small
 * records below, and we map those to our own Quake objects.
 *
 * Results are cached for 10 minutes so every dashboard load does not call USGS.
 * If USGS is unreachable, the app keeps working: we return the last good result
 * (or an "unavailable" feed) instead of throwing an error.
 */
@Service
public class EarthquakeService {

    private static final Logger log = LoggerFactory.getLogger(EarthquakeService.class);

    private static final String SOURCE = "USGS Earthquake Hazards Program";
    private static final String REGION = "India and nearby region";

    // Bounding box roughly covering India and its neighbourhood, M3.0+, newest first.
    private static final String URL = "https://earthquake.usgs.gov/fdsnws/event/1/query"
            + "?format=geojson&orderby=time&limit=5&minmagnitude=3"
            + "&minlatitude=6&maxlatitude=37&minlongitude=68&maxlongitude=98";

    private static final Duration CACHE_TTL = Duration.ofMinutes(10);
    private static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(1);

    /** What our own API returns to the browser. */
    public record EarthquakeFeed(boolean available, String source, String region,
                                 String fetchedAt, List<Quake> quakes) {
    }

    public record Quake(double magnitude, String place, String time, double depthKm, String url) {
    }

    // ---- shapes of the USGS GeoJSON we read (unknown fields are ignored) ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UsgsResponse(List<UsgsFeature> features) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UsgsFeature(UsgsProperties properties, UsgsGeometry geometry) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UsgsProperties(Double mag, String place, Long time, String url) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UsgsGeometry(List<Double> coordinates) {
    }

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    private EarthquakeFeed cached;
    private Instant nextAttempt = Instant.EPOCH;

    public EarthquakeService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public synchronized EarthquakeFeed latest() {
        Instant now = Instant.now();
        if (now.isBefore(nextAttempt)) {
            return cachedOrUnavailable();
        }
        try {
            cached = new EarthquakeFeed(true, SOURCE, REGION, now.toString(), fetchFromUsgs());
            nextAttempt = now.plus(CACHE_TTL);
        } catch (Exception e) {
            log.warn("Could not fetch earthquakes from USGS: {}", e.getMessage());
            nextAttempt = now.plus(RETRY_AFTER_FAILURE);
        }
        return cachedOrUnavailable();
    }

    private List<Quake> fetchFromUsgs() {
        String body = restClient.get().uri(URL).retrieve().body(String.class);
        UsgsResponse response = objectMapper.readValue(body, UsgsResponse.class);

        List<Quake> quakes = new ArrayList<>();
        if (response == null || response.features() == null) {
            return quakes;
        }
        for (UsgsFeature f : response.features()) {
            UsgsProperties p = f.properties();
            if (p == null || p.mag() == null || p.time() == null) {
                continue;
            }
            // GeoJSON coordinates are [longitude, latitude, depth in km]
            double depth = 0;
            if (f.geometry() != null && f.geometry().coordinates() != null
                    && f.geometry().coordinates().size() > 2) {
                depth = f.geometry().coordinates().get(2);
            }
            quakes.add(new Quake(
                    p.mag(),
                    p.place() != null ? p.place() : "Unknown location",
                    Instant.ofEpochMilli(p.time()).toString(),
                    depth,
                    p.url() != null ? p.url() : ""));
        }
        return quakes;
    }

    private EarthquakeFeed cachedOrUnavailable() {
        return cached != null
                ? cached
                : new EarthquakeFeed(false, SOURCE, REGION, "", List.of());
    }
}
