package com.bhagwat.scm.customerService.command.controller;
import com.bhagwat.scm.customerService.command.entity.Customer;
import com.bhagwat.scm.customerService.command.repository.JpaCustomerRepository;
import com.bhagwat.scm.customerService.command.service.CustomerCommandService;
import com.bhagwat.scm.customerService.security.InternalKeyGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;
/**
 * Sends customer-events again for customers that already exist (CUSTOMER_UPDATED with the addresses as they are now), for followers that were not listening when the
 * customer was made or changed (a new follower such as locationManager, a rebuilt read model). A follower applies an event it already has without harm. Service key only.
 */
@RestController
@RequestMapping("/api/internal/customers")
@RequiredArgsConstructor
public class CustomerRepublishController {
    private final JpaCustomerRepository customerRepository;
    private final CustomerCommandService customerCommands;
    private final TransactionTemplate tx;
    private final InternalKeyGuard internalKey;
    /** One customer per transaction, so a long run holds no long transaction and a failure on one customer does not undo the others. */
    @PostMapping("/republish")
    public ResponseEntity<Map<String, Object>> republish(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                         @RequestParam(required = false) UUID customerId) {
        internalKey.require(key);
        List<UUID> ids = customerId != null ? List.of(customerId) : customerRepository.findAll().stream().map(Customer::getId).toList();
        int sent = 0, failed = 0;
        for (UUID id : ids) {
            try {
                Boolean ok = tx.execute(s -> customerRepository.findById(id).map(c -> { customerCommands.publishCustomerChanged(c); return true; }).orElse(false));
                if (Boolean.TRUE.equals(ok)) sent++; else failed++;
            } catch (RuntimeException e) { failed++; }
        }
        return ResponseEntity.ok(Map.of("republished", sent, "failed", failed));
    }
}
