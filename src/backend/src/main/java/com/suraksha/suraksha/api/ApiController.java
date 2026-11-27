package com.suraksha.suraksha.api;

import com.suraksha.suraksha.assessment.AssessmentAttemptRepository;
import com.suraksha.suraksha.drill.DrillParticipantRepository;
import com.suraksha.suraksha.external.EarthquakeService;
import com.suraksha.suraksha.external.WeatherService;
import com.suraksha.suraksha.learning.LearningModuleRepository;
import com.suraksha.suraksha.learning.ModuleSummary;
import com.suraksha.suraksha.progress.ModuleProgressRepository;
import com.suraksha.suraksha.user.AppUser;
import com.suraksha.suraksha.user.AppUserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

/**
 * Read-only JSON REST API.
 *
 * Unlike the page controllers (which return Thymeleaf template names),
 * a @RestController returns objects that Spring converts to JSON using Jackson.
 * All endpoints need a logged-in session, same as the rest of the app
 * (SecurityConfig: anyRequest().authenticated()).
 */
@RestController
@RequestMapping("/api")
public class ApiController {

    /** One module, with the logged-in user's progress in it. */
    public record ModuleDto(
            Long id,
            String hazardCode,
            String hazardName,
            String title,
            String description,
            long totalLessons,
            long completedLessons,
            int progressPercent) {
    }

    /** The logged-in user's overall progress (same numbers as the dashboard/profile). */
    public record ProgressDto(
            String username,
            int overallProgress,
            long totalLessons,
            long completedLessons,
            long completedDrills,
            long completedAssessments) {
    }

    private final AppUserRepository appUserRepository;
    private final LearningModuleRepository learningModuleRepository;
    private final ModuleProgressRepository moduleProgressRepository;
    private final AssessmentAttemptRepository assessmentAttemptRepository;
    private final DrillParticipantRepository drillParticipantRepository;
    private final EarthquakeService earthquakeService;
    private final WeatherService weatherService;

    public ApiController(AppUserRepository appUserRepository,
                         LearningModuleRepository learningModuleRepository,
                         ModuleProgressRepository moduleProgressRepository,
                         AssessmentAttemptRepository assessmentAttemptRepository,
                         DrillParticipantRepository drillParticipantRepository,
                         EarthquakeService earthquakeService,
                         WeatherService weatherService) {
        this.appUserRepository = appUserRepository;
        this.learningModuleRepository = learningModuleRepository;
        this.moduleProgressRepository = moduleProgressRepository;
        this.assessmentAttemptRepository = assessmentAttemptRepository;
        this.drillParticipantRepository = drillParticipantRepository;
        this.earthquakeService = earthquakeService;
        this.weatherService = weatherService;
    }

    /** GET /api/modules : every published module with this user's lesson progress. */
    @GetMapping("/modules")
    public List<ModuleDto> modules(@AuthenticationPrincipal UserDetails principal) {
        AppUser user = appUserRepository.findByUsername(principal.getUsername()).orElseThrow();

        List<ModuleDto> result = new ArrayList<>();
        for (ModuleSummary m : learningModuleRepository.findPublishedModulesEnglish()) {
            long total = moduleProgressRepository.countPublishedLessonsInModule(m.getId());
            long done = moduleProgressRepository.countCompletedLessonsForUserModule(user.getId(), m.getId());
            result.add(new ModuleDto(
                    m.getId(), m.getHazardCode(), m.getHazardName(),
                    m.getTitle(), m.getDescription(),
                    total, done, percent(done, total)));
        }
        return result;
    }

    /** GET /api/progress : this user's overall progress and activity counts. */
    @GetMapping("/progress")
    public ProgressDto progress(@AuthenticationPrincipal UserDetails principal) {
        AppUser user = appUserRepository.findByUsername(principal.getUsername()).orElseThrow();

        long totalLessons = 0;
        long completedLessons = 0;
        for (ModuleSummary m : learningModuleRepository.findPublishedModulesEnglish()) {
            totalLessons += moduleProgressRepository.countPublishedLessonsInModule(m.getId());
            completedLessons += moduleProgressRepository.countCompletedLessonsForUserModule(user.getId(), m.getId());
        }

        return new ProgressDto(
                user.getUsername(),
                percent(completedLessons, totalLessons),
                totalLessons,
                completedLessons,
                drillParticipantRepository.countByUserIdAndStatus(user.getId(), "COMPLETED"),
                assessmentAttemptRepository.countByUserIdAndStatus(user.getId(), "SUBMITTED"));
    }

    /** GET /api/earthquakes : latest earthquakes near India, fetched from the USGS API. */
    @GetMapping("/earthquakes")
    public EarthquakeService.EarthquakeFeed earthquakes() {
        return earthquakeService.latest();
    }

    /** GET /api/weather?city=Bhopal : current weather and 3-day rain outlook from Open-Meteo. */
    @GetMapping("/weather")
    public WeatherService.WeatherFeed weather(
            @RequestParam(name = "city", defaultValue = WeatherService.DEFAULT_CITY) String city) {
        try {
            return weatherService.latest(city);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    private static int percent(long done, long total) {
        return total > 0 ? (int) Math.min(100, Math.round((done * 100.0) / total)) : 0;
    }
}
