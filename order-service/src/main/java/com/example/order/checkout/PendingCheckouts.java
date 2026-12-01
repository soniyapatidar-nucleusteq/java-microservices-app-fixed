package com.example.order.checkout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Finishes the checkouts accepted as PENDING while inventory-service was unavailable: every 10 s,
 * oldest first, it reserves their stock and confirms them. It waits while the circuit breaker is open,
 * and stops at the first checkout that is still waiting.
 */
@Component
public class PendingCheckouts {

    private static final Logger log = LoggerFactory.getLogger(PendingCheckouts.class);

    private final CheckoutRepository checkouts;
    private final CheckoutWorkflow workflow;
    private final InventoryClient inventory;

    public PendingCheckouts(CheckoutRepository checkouts, CheckoutWorkflow workflow, InventoryClient inventory) {
        this.checkouts = checkouts;
        this.workflow = workflow;
        this.inventory = inventory;
    }

    @Scheduled(initialDelay = 10_000, fixedDelay = 10_000)
    public void retry() {
        List<Checkout> waiting = checkouts.findTop20ByStatusAndPendingReasonIsNotNullOrderByIdAsc(Checkout.Status.PENDING);
        if (waiting.isEmpty() || !inventory.callsPermitted()) {
            return;
        }
        for (Checkout checkout : waiting) {
            Checkout result;
            try {
                result = workflow.process(checkout, CheckoutWorkflow.lines(checkout.getBasket()));
            } catch (RuntimeException e) {
                continue;  // failed for its own reason (e.g. out of stock); process() has recorded and logged it
            }
            if (result.getStatus() == Checkout.Status.PENDING) {
                return;    // inventory-service is still unavailable
            }
            log.info("Checkout {} confirmed after waiting for inventory-service", result.getId());
        }
    }
}
