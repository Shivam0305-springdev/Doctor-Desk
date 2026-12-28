package com.shivam.doctordesk.portal;

import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.portal.PortalDirectoryService.ClinicContextView;
import com.shivam.doctordesk.portal.PortalDirectoryService.ClinicProfilePatch;
import com.shivam.doctordesk.portal.PortalDirectoryService.FaqEntry;
import com.shivam.doctordesk.portal.PortalScheduleService.ClinicView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * Clinic settings and profile for the portal. Issue #35:
 * {@code slotDurationMins} is the clinic default consult length — a new
 * doctor's {@code consultMins} starts from it, and schedule capacity
 * derives from {@code consultMins}. Issue #38 adds the patient-facing
 * profile (display name, address, city, timezone, contact, consultation
 * fee, services, FAQ) with monotonic {@code profileVersion} versioning.
 * The clinic comes from the JWT; reads are for every role, edits are
 * ADMIN-only (enforced in {@link PortalDirectoryService}).
 *
 * <pre>
 * GET   /api/clinic           profile + settings (ETag, If-None-Match -&gt; 304)
 * PATCH /api/clinic           {name?/displayName?, slotDurationMins?, address?,
 *                              city?, timezone?, contactPhone?, contactEmail?,
 *                              consultationFeePaise?, services?, faq?}
 * GET   /api/clinic/context   versioned AI-service context (ETag, 304)
 * </pre>
 *
 * <p><b>FAQ/context versioning for the AI service (#27).</b> Every actual
 * profile change bumps {@code profileVersion} once and changes the
 * strong {@code ETag} ({@code "clinic-profile-v<version>"}); poll
 * {@code /api/clinic/context} with {@code If-None-Match} and a clinic
 * JWT — unchanged answers 304 with no body, so clinic info edits reflect
 * in bot/AI answers without a deploy and without refetching unchanged
 * context. This endpoint is context only; no AI/LLM logic lives here.
 */
@RestController
@RequestMapping("/api/clinic")
@PreAuthorize("hasAnyRole('ADMIN', 'RECEPTION', 'DOCTOR')")
public class PortalClinicController {

    private final PortalDirectoryService directory;

    public PortalClinicController(PortalDirectoryService directory) {
        this.directory = directory;
    }

    /** One FAQ entry in a profile patch. */
    public record FaqEntryRequest(
            @Size(max = 300) String question,
            @Size(max = 2000) String answer) {

        FaqEntry toEntry() {
            return new FaqEntry(question, answer);
        }
    }

    public record PatchClinicRequest(
            @Size(max = 150) String name,
            @Size(max = 150) String displayName,
            @Min(1) @Max(240) Integer slotDurationMins,
            @Size(max = 500) String address,
            @Size(max = 100) String city,
            @Size(max = 50) String timezone,
            @Size(max = 20) String contactPhone,
            @Size(max = 254) String contactEmail,
            @Min(0) Long consultationFeePaise,
            @Size(max = 50) List<@Size(max = 150) String> services,
            @Size(max = 50) List<@Valid FaqEntryRequest> faq) {

        ClinicProfilePatch toPatch() {
            return new ClinicProfilePatch(name, displayName, slotDurationMins, address, city,
                    timezone, contactPhone, contactEmail, consultationFeePaise, services,
                    faq == null ? null : faq.stream().map(FaqEntryRequest::toEntry).toList());
        }
    }

    @GetMapping
    public ResponseEntity<ClinicView> getClinic(
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
            String ifNoneMatch) {
        ClinicView view = directory.getClinic(ClinicPrincipal.requireCurrent());
        return conditional(view, view.profileVersion(), ifNoneMatch);
    }

    @PatchMapping
    public ResponseEntity<ClinicView> patchClinic(
            @Valid @RequestBody PatchClinicRequest request) {
        ClinicView view = directory.patchClinic(ClinicPrincipal.requireCurrent(),
                request.toPatch());
        return ResponseEntity.ok()
                .eTag(PortalDirectoryService.profileEtag(view.profileVersion()))
                .cacheControl(CacheControl.noCache())
                .body(view);
    }

    /** Versioned clinic context for the AI service (#27); see class doc. */
    @GetMapping("/context")
    public ResponseEntity<ClinicContextView> getClinicContext(
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
            String ifNoneMatch) {
        ClinicContextView view = directory.getClinicContext(ClinicPrincipal.requireCurrent());
        return conditional(view, view.profileVersion(), ifNoneMatch);
    }

    private static <T> ResponseEntity<T> conditional(T view, long profileVersion,
                                                     String ifNoneMatch) {
        String etag = PortalDirectoryService.profileEtag(profileVersion);
        if (matches(ifNoneMatch, etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(etag)
                    .cacheControl(CacheControl.noCache())
                    .build();
        }
        return ResponseEntity.ok()
                .eTag(etag)
                .cacheControl(CacheControl.noCache())
                .body(view);
    }

    private static boolean matches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String candidate : ifNoneMatch.split(",")) {
            String value = candidate.strip();
            if (value.startsWith("W/")) {
                value = value.substring(2).strip();
            }
            if ("*".equals(value) || etag.equals(value)) {
                return true;
            }
        }
        return false;
    }
}
