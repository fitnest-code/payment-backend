package az.fitnest.payment.controller;

import az.fitnest.payment.dto.abb.bnpl.AbbBnplAdminCounts;
import az.fitnest.payment.dto.abb.bnpl.AbbBnplAdminDetail;
import az.fitnest.payment.dto.abb.bnpl.AbbBnplAdminListItem;
import az.fitnest.payment.service.AbbBnplAdminService;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Admin back-office of ABB Böl ödə (ABB BNPL) orders. Reads are DB-only and ignore maintenance mode. */
@RestController
@RequestMapping("/api/v1/admin/abb-bnpl")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
@Tag(name = "ABB Böl ödə (admin)")
public class AbbBnplAdminController {

    private final AbbBnplAdminService service;

    @GetMapping
    public Page<AbbBnplAdminListItem> list(
            @RequestParam(required = false, name = "q") String query,
            @RequestParam(required = false) List<String> status,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return service.list(query, status, dateFrom, dateTo, page, size);
    }

    @GetMapping("/counts")
    public AbbBnplAdminCounts counts() {
        return service.counts();
    }

    @GetMapping("/{reference}")
    public AbbBnplAdminDetail detail(@PathVariable String reference) {
        return service.detail(reference);
    }

    /** Asks ABB for this order only; 429 within the cooldown, 502 when ABB is unreachable. */
    @PostMapping("/{reference}/refresh")
    public AbbBnplAdminDetail refresh(@PathVariable String reference, Authentication authentication) {
        Long adminId = authentication != null && authentication.getPrincipal() instanceof Long l ? l : null;
        return service.refresh(reference, adminId);
    }
}
