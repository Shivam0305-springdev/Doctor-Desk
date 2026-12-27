package com.shivam.doctordesk.portal;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.shivam.doctordesk.auth.ClinicPrincipal;
import com.shivam.doctordesk.portal.PortalDirectoryService.CsvExport;

/**
 * DPDP-aware CSV data export for clinic records (issue #38).
 * {@code ADMIN} only; the clinic comes from the JWT and every export
 * writes an audit row (actor, row count, filters — never the exported
 * PII itself) in the same transaction. Responses are
 * {@code text/csv} attachments with {@code Cache-Control: no-store};
 * {@code X-Export-Rows} / {@code X-Export-Truncated} report the size.
 *
 * <pre>
 * GET /api/exports/patients.csv?search=&amp;optedOut=
 * GET /api/exports/appointments.csv?from=YYYY-MM-DD&amp;to=YYYY-MM-DD
 * </pre>
 *
 * Appointments default to the last 90 clinic-local days; the range is
 * capped at 366 days and both exports at 50,000 rows (truncation is
 * flagged, never silent).
 */
@RestController
@RequestMapping("/api/exports")
@PreAuthorize("hasRole('ADMIN')")
public class PortalExportController {

    private final PortalDirectoryService directory;

    public PortalExportController(PortalDirectoryService directory) {
        this.directory = directory;
    }

    @GetMapping("/patients.csv")
    public ResponseEntity<byte[]> patients(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Boolean optedOut) {
        return csv(directory.exportPatients(ClinicPrincipal.requireCurrent(), search, optedOut));
    }

    @GetMapping("/appointments.csv")
    public ResponseEntity<byte[]> appointments(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return csv(directory.exportAppointments(ClinicPrincipal.requireCurrent(), from, to));
    }

    private static ResponseEntity<byte[]> csv(CsvExport export) {
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + export.filename() + "\"")
                .header("X-Export-Rows", String.valueOf(export.rows()))
                .header("X-Export-Truncated", String.valueOf(export.truncated()))
                .cacheControl(CacheControl.noStore())
                .body(export.content().getBytes(StandardCharsets.UTF_8));
    }
}
