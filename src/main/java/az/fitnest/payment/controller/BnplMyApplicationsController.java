package az.fitnest.payment.controller;

import az.fitnest.payment.dto.abb.bnpl.BnplApplicationsPage;
import az.fitnest.payment.dto.abb.bnpl.BnplStatusResponse;
import az.fitnest.payment.service.BnplMyApplicationsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/v1/me/bnpl-applications")
@RequiredArgsConstructor
@Tag(name = "Hissəli alış müraciətlərim", description = "ABB BNPL və Böl ödə müraciətləri (SCRUM-315)")
public class BnplMyApplicationsController {

    private final BnplMyApplicationsService service;

    @Operation(summary = "ABB və Böl ödə müraciətləri bir siyahıda, ən yenisi əvvəl",
            description = "status: vergüllə bir neçə dəyər (ABB və ya Böl ödə statusları). "
                    + "dateFrom/dateTo: yyyy-MM-dd, Bakı vaxtı, hər ikisi daxil. size maksimum 50.")
    @GetMapping
    public BnplApplicationsPage list(@RequestParam(defaultValue = "0") int page,
                                     @RequestParam(defaultValue = "20") int size,
                                     @RequestParam(required = false) List<String> status,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
                                     Authentication authentication) {
        return service.list(userId(authentication), page, size, status, dateFrom, dateTo);
    }

    @Operation(summary = "ABB müraciətinin detalı və status tarixçəsi",
            description = "ABB API-si çağırılmır. Bitməmiş sorğunun son vəziyyəti üçün /api/v2/payment/abb/bnpl/status/{id}.")
    @GetMapping("/ABB_BNPL/{reference}")
    public BnplStatusResponse abb(@PathVariable String reference, Authentication authentication) {
        return service.abbDetail(userId(authentication), reference);
    }

    private static Long userId(Authentication authentication) {
        return (Long) authentication.getPrincipal();
    }
}
