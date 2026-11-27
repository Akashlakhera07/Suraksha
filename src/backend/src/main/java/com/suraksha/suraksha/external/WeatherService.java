package com.suraksha.suraksha.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Calls the public Open-Meteo API (https://open-meteo.com) for current weather
 * and a 3-day rain forecast. No API key is needed.
 *
 * Only a fixed list of cities is allowed, so the browser can never make our
 * server call an arbitrary location or URL.
 *
 * The "rain risk" is a simple rule of thumb based on total rain in the next
 * 3 days. It is NOT an official weather warning.
 *
 * Results are cached per city for 10 minutes. If Open-Meteo is unreachable the
 * app keeps working and returns the last good result (or an "unavailable" feed).
 */
@Service
public class WeatherService {

    private static final Logger log = LoggerFactory.getLogger(WeatherService.class);

    private static final String SOURCE = "Open-Meteo";
    public static final String DEFAULT_CITY = "Bhopal";

    private static final Map<String, double[]> CITIES = Map.of(
            "Bhopal", new double[] { 23.2599, 77.4126 },
            "Delhi", new double[] { 28.6139, 77.2090 },
            "Mumbai", new double[] { 19.0760, 72.8777 },
            "Chennai", new double[] { 13.0827, 80.2707 },
            "Kolkata", new double[] { 22.5726, 88.3639 });

    private static final Duration CACHE_TTL = Duration.ofMinutes(10);
    private static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(1);

    /** What our own API returns to the browser. */
    public record WeatherFeed(boolean available, String source, String city,
                              double temperatureC, double windKmh, String condition,
                              double rainNext3DaysMm, String rainRisk, String advice,
                              String fetchedAt) {
    }

    // ---- shapes of the Open-Meteo JSON we read (unknown fields are ignored) ----

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MeteoResponse(MeteoCurrent current, MeteoDaily daily) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MeteoCurrent(@JsonProperty("temperature_2m") Double temperature,
                               @JsonProperty("wind_speed_10m") Double windSpeed,
                               @JsonProperty("weather_code") Integer weatherCode) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MeteoDaily(@JsonProperty("precipitation_sum") List<Double> precipitationSum) {
    }

    private record CacheEntry(WeatherFeed feed, Instant nextAttempt) {
    }

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final Map<String, CacheEntry> cache = new HashMap<>();

    public WeatherService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /** @throws IllegalArgumentException if the city is not in the allowed list */
    public synchronized WeatherFeed latest(String city) {
        double[] coords = CITIES.get(city);
        if (coords == null) {
            throw new IllegalArgumentException("Unknown city: " + city);
        }

        Instant now = Instant.now();
        CacheEntry entry = cache.get(city);
        if (entry != null && now.isBefore(entry.nextAttempt())) {
            return entry.feed();
        }

        WeatherFeed lastGood = entry != null ? entry.feed() : null;
        try {
            WeatherFeed fresh = fetch(city, coords[0], coords[1], now);
            cache.put(city, new CacheEntry(fresh, now.plus(CACHE_TTL)));
            return fresh;
        } catch (Exception e) {
            log.warn("Could not fetch weather for {}: {}", city, e.getMessage());
            WeatherFeed fallback = lastGood != null ? lastGood : unavailable(city);
            cache.put(city, new CacheEntry(fallback, now.plus(RETRY_AFTER_FAILURE)));
            return fallback;
        }
    }

    private WeatherFeed fetch(String city, double lat, double lon, Instant now) {
        String url = "https://api.open-meteo.com/v1/forecast"
                + "?latitude=" + lat + "&longitude=" + lon
                + "&current=temperature_2m,wind_speed_10m,weather_code"
                + "&daily=precipitation_sum&forecast_days=3&timezone=auto";

        String body = restClient.get().uri(url).retrieve().body(String.class);
        MeteoResponse r = objectMapper.readValue(body, MeteoResponse.class);
        if (r == null || r.current() == null || r.current().temperature() == null) {
            throw new IllegalStateException("Unexpected response from Open-Meteo");
        }

        double rain3 = 0;
        if (r.daily() != null && r.daily().precipitationSum() != null) {
            for (Double d : r.daily().precipitationSum()) {
                if (d != null) {
                    rain3 += d;
                }
            }
        }
        rain3 = Math.round(rain3 * 10.0) / 10.0;

        String risk;
        String advice;
        if (rain3 >= 100) {
            risk = "High";
            advice = "Very heavy rain expected. Review flood safety steps and evacuation routes.";
        } else if (rain3 >= 40) {
            risk = "Moderate";
            advice = "Significant rain expected. Keep drains and evacuation routes clear.";
        } else {
            risk = "Low";
            advice = "No heavy rain expected in the next 3 days.";
        }

        return new WeatherFeed(
                true, SOURCE, city,
                r.current().temperature(),
                r.current().windSpeed() != null ? r.current().windSpeed() : 0,
                describe(r.current().weatherCode()),
                rain3, risk, advice, now.toString());
    }

    private WeatherFeed unavailable(String city) {
        return new WeatherFeed(false, SOURCE, city, 0, 0, "", 0, "", "", "");
    }

    /** Translates the WMO weather code used by Open-Meteo into plain words. */
    private static String describe(Integer code) {
        if (code == null) return "Unknown";
        if (code == 0) return "Clear sky";
        if (code <= 3) return "Partly cloudy";
        if (code == 45 || code == 48) return "Fog";
        if (code >= 51 && code <= 57) return "Drizzle";
        if (code >= 61 && code <= 67) return "Rain";
        if (code >= 71 && code <= 77) return "Snow";
        if (code >= 80 && code <= 82) return "Rain showers";
        if (code >= 95) return "Thunderstorm";
        return "Cloudy";
    }
}
