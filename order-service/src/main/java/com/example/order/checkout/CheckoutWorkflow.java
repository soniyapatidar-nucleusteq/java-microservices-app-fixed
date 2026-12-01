package com.example.order.checkout;

import com.example.order.OrderRepository;
import com.example.order.ProductOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * A checkout, step by step:
 *
 *   reserve-stock  each basket line's units are reserved in inventory-service
 *   price          the basket is priced (volume discount, coupon, tax)
 *   record-orders  one order per basket line
 *   confirm        the checkout is confirmed and goes on the audit trail
 *
 * When a step fails, the stock already reserved is released and the checkout is
 * marked failed.
 */
@Service
public class CheckoutWorkflow {

    private static final Logger log = LoggerFactory.getLogger(CheckoutWorkflow.class);
    static final int MAX_LINES = 20;

    private final CheckoutRepository checkouts;
    private final OrderRepository orders;
    private final InventoryClient inventory;
    private final PricingEngine pricing;
    private final InvoiceCheck invoiceCheck;
    private final WorkflowTrace trace;
    private final CheckoutAudit audit;
    private final PackingSlipPrinter slips;

    public CheckoutWorkflow(CheckoutRepository checkouts, OrderRepository orders, InventoryClient inventory,
                            PricingEngine pricing, InvoiceCheck invoiceCheck, WorkflowTrace trace, CheckoutAudit audit,
                            PackingSlipPrinter slips) {
        this.checkouts = checkouts;
        this.orders = orders;
        this.inventory = inventory;
        this.pricing = pricing;
        this.invoiceCheck = invoiceCheck;
        this.trace = trace;
        this.audit = audit;
        this.slips = slips;
    }

    public Checkout run(CheckoutRequest request) {
        validate(request);
        int units = request.lines().stream().mapToInt(CheckoutRequest.Line::quantity).sum();
        Checkout checkout = checkouts.save(new Checkout(request.customer().trim(), request.couponCode(), units, basket(request.lines())));
        long id = checkout.getId();
        log.info("Checkout {} started for {}: {} lines, {} units", id, checkout.getCustomer(), request.lines().size(), units);
        return process(checkout, request.lines());
    }

    /**
     * Runs the steps of a new checkout, or of one accepted earlier as PENDING (PendingCheckouts).
     * While calls to inventory-service go through Resilience4j and it is unavailable, the checkout is
     * not failed: it is accepted as PENDING instead (hold).
     */
    public Checkout process(Checkout checkout, List<CheckoutRequest.Line> lines) {
        long id = checkout.getId();
        String step = "reserve-stock";
        List<PricingEngine.PricedLine> held = new ArrayList<>();
        try {
            for (CheckoutRequest.Line line : lines) {
                InventoryClient.StockItem item = inventory.reserve(line.itemId(), line.quantity(), id);
                held.add(new PricingEngine.PricedLine(item.id(), item.name(), line.quantity(), item.unitPrice()));
            }
            trace.step(step, id, "ok");

            step = "price";
            PricingEngine.Quote quote = pricing.quote(held, checkout.getCouponCode());
            trace.step(step, id, "ok");

            step = "record-orders";
            List<ProductOrder> recorded = new ArrayList<>();
            for (PricingEngine.PricedLine line : held) {
                recorded.add(orders.save(new ProductOrder(line.name(), PricingEngine.cents(line.amount()), line.quantity(),
                    id, line.itemId())));
            }
            trace.step(step, id, "ok");

            step = "confirm";
            checkout.confirm(quote);
            checkouts.save(checkout);
            trace.step(step, id, "ok");
            log.info("Checkout {} confirmed: subtotal {}, discounts {} + {}, tax {}, total {}", id,
                quote.subtotal(), quote.volumeDiscount(), quote.couponDiscount(), quote.tax(), quote.total());
            audit.confirmed(checkout);

            double invoice = invoiceCheck.invoiceTotal(held, checkout.getCouponCode());
            if (!invoiceCheck.matches(checkout.getTotal(), invoice)) {
                audit.invoiceMismatch(checkout, invoice);
            }
            slips.print(id, checkout.getCustomer(), recorded);
            return checkout;
        } catch (OutOfStockException | InvalidCheckoutException e) {
            trace.step(step, id, "failed");
            log.warn("Checkout {} stopped at {}: {}", id, step, e.getMessage());
            fail(checkout, held, e instanceof OutOfStockException ? "out of stock" : "invalid basket");
            throw e;
        } catch (InventoryUnavailableException e) {
            if (inventory.isResilience4j()) {
                trace.step(step, id, "pending");
                return hold(checkout, held, lines, e);
            }
            trace.step(step, id, "failed");
            log.error("Checkout {} could not be placed, failed at {}: {}", id, step, e.getMessage(), e);
            fail(checkout, held, e.getReason());
            throw e.forCheckout(id);
        } catch (RuntimeException e) {
            trace.step(step, id, "failed");
            log.warn("Checkout {} failed at {}: {}", id, step, e.toString());
            fail(checkout, held, "internal error");
            throw e;
        }
    }

    /** Prints a confirmed checkout's packing slip again (the dock lost it, or it was held). */
    public boolean reprintSlip(long id) {
        Checkout checkout = checkouts.findById(id)
            .orElseThrow(() -> new InvalidCheckoutException("There is no checkout " + id));
        if (checkout.getStatus() != Checkout.Status.CONFIRMED) {
            throw new InvalidCheckoutException("Checkout " + id + " was not confirmed, it has no packing slip");
        }
        return slips.print(id, checkout.getCustomer(), orders.findByCheckoutIdOrderById(id));
    }

    public List<Checkout> recent() {
        return checkouts.findTop20ByOrderByIdDesc();
    }

    private void validate(CheckoutRequest request) {
        if (request == null || request.customer() == null || request.customer().isBlank()) {
            throw new InvalidCheckoutException("A checkout needs a customer");
        }
        if (request.lines() == null || request.lines().isEmpty()) {
            throw new InvalidCheckoutException("The basket is empty");
        }
        if (request.lines().size() > MAX_LINES) {
            throw new InvalidCheckoutException("A basket holds at most " + MAX_LINES + " lines");
        }
        for (CheckoutRequest.Line line : request.lines()) {
            if (line.itemId() == null || line.quantity() <= 0) {
                throw new InvalidCheckoutException("Every basket line needs an item and at least one unit");
            }
        }
    }

    /** Puts back what was reserved, then records the checkout as failed. */
    private void fail(Checkout checkout, List<PricingEngine.PricedLine> held, String reason) {
        release(checkout, held);
        checkout.fail(reason);
        checkouts.save(checkout);
        audit.cancelled(checkout, reason);
    }

    private void release(Checkout checkout, List<PricingEngine.PricedLine> held) {
        for (PricingEngine.PricedLine line : held) {
            try {
                inventory.release(line.itemId(), line.quantity(), checkout.getId());
            } catch (RuntimeException e) {
                log.error("Checkout {}: could not return {} x '{}' to stock, release them by hand: {}",
                    checkout.getId(), line.quantity(), line.name(), e.getMessage());
            }
        }
    }

    /**
     * Fallback while inventory-service is unavailable (Resilience4j on): the checkout is accepted as
     * PENDING, priced from the items' last known prices. PendingCheckouts reserves its stock and confirms
     * it once inventory-service answers again. An item that was never seen cannot be priced: the checkout
     * then fails as it would without the fallback.
     */
    private Checkout hold(Checkout checkout, List<PricingEngine.PricedLine> held, List<CheckoutRequest.Line> lines,
                          InventoryUnavailableException cause) {
        release(checkout, held);
        List<PricingEngine.PricedLine> priced = new ArrayList<>();
        for (CheckoutRequest.Line line : lines) {
            InventoryClient.StockItem item = inventory.lastKnown(line.itemId());
            if (item == null) {
                log.error("Checkout {} could not be placed: item {} has no known price and {}",
                    checkout.getId(), line.itemId(), cause.getMessage(), cause);
                fail(checkout, List.of(), cause.getReason());
                throw cause.forCheckout(checkout.getId());
            }
            priced.add(new PricingEngine.PricedLine(item.id(), item.name(), line.quantity(), item.unitPrice()));
        }
        checkout.hold(pricing.quote(priced, checkout.getCouponCode()), "waiting for inventory-service");
        checkouts.save(checkout);
        log.warn("Checkout {} accepted as PENDING (fallback), total {} from the last known prices: {}. "
            + "Its stock is reserved when inventory-service answers again", checkout.getId(), checkout.getTotal(),
            cause.getMessage());
        return checkout;
    }

    /** "5x1,7x2": item id x units, per basket line. */
    static String basket(List<CheckoutRequest.Line> lines) {
        StringBuilder text = new StringBuilder();
        for (CheckoutRequest.Line line : lines) {
            if (text.length() > 0) text.append(',');
            text.append(line.itemId()).append('x').append(line.quantity());
        }
        return text.toString();
    }

    static List<CheckoutRequest.Line> lines(String basket) {
        List<CheckoutRequest.Line> lines = new ArrayList<>();
        for (String line : basket.split(",")) {
            String[] parts = line.split("x");
            lines.add(new CheckoutRequest.Line(Long.parseLong(parts[0]), Integer.parseInt(parts[1])));
        }
        return lines;
    }
}
