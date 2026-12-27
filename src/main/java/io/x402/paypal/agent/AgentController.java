package io.x402.paypal.agent;

import java.util.List;
import java.util.Map;

import io.x402.paypal.payments.PaymentAttemptView;
import io.x402.paypal.payments.PaymentService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/agents")
public class AgentController {

    private final AgentService agentService;
    private final PaymentService paymentService;

    public AgentController(AgentService agentService, PaymentService paymentService) {
        this.agentService = agentService;
        this.paymentService = paymentService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AgentService.AgentBootstrap create(@Valid @RequestBody CreateAgentRequest request) {
        return agentService.create(request.name(), request.budgetCents());
    }

    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) {
        String principalId = (String) request.getAttribute(AgentAuthFilter.PRINCIPAL_ID_ATTRIBUTE);
        PrincipalEntity principal = agentService.requireActive(principalId);
        return Map.of(
                "agentId", principal.getId(),
                "name", principal.getName(),
                "budgetCents", principal.getBudgetCents(),
                "spentCents", principal.getSpentCents(),
                "periodStart", principal.getPeriodStart().toString(),
                "status", principal.getStatus()
        );
    }

    @PostMapping("/me/rotate-key")
    public AgentService.RotatedKey rotateKey(HttpServletRequest request) {
        String principalId = (String) request.getAttribute(AgentAuthFilter.PRINCIPAL_ID_ATTRIBUTE);
        return agentService.rotateKey(principalId);
    }

    @GetMapping("/me/spend-summary")
    public ResponseEntity<PaymentService.SpendSummary> spendSummary(HttpServletRequest request) {
        String principalId = (String) request.getAttribute(AgentAuthFilter.PRINCIPAL_ID_ATTRIBUTE);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(paymentService.spendSummary(principalId));
    }

    @GetMapping("/me/payments")
    public List<PaymentAttemptView> payments(HttpServletRequest request,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) Integer limit) {
        String principalId = (String) request.getAttribute(AgentAuthFilter.PRINCIPAL_ID_ATTRIBUTE);
        return paymentService.history(principalId, status, limit);
    }

    public record CreateAgentRequest(
            @NotBlank @Size(max = 120) String name,
            @Min(100) long budgetCents
    ) {
    }
}
