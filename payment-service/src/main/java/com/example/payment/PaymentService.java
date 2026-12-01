package com.example.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Takes payments for checkouts, one payment per checkout. For every payment it asks order-service what
 * the checkout costs and who it is for (OrderClient): when order-service does not answer within 3 s, the
 * payment fails.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final OrderClient orders;

    public PaymentService(PaymentRepository payments, OrderClient orders) {
        this.payments = payments;
        this.orders = orders;
    }

    public Payment capture(PaymentRequest request) {
        if (request == null || request.checkoutId() == null) {
            throw new InvalidPaymentException("A payment needs the checkout it pays for");
        }
        long id = request.checkoutId();
        if (payments.existsByCheckoutId(id)) {
            throw new InvalidPaymentException("Checkout " + id + " is already paid");
        }
        OrderClient.Checkout checkout;
        try {
            checkout = orders.getCheckout(id);
        } catch (OrderUnavailableException e) {
            log.error("Payment for checkout {} failed: {}", id, e.getMessage(), e);
            throw e;
        }
        if ("FAILED".equals(checkout.status())) {
            log.error("Payment for checkout {} failed: the order could not be placed", id);
            throw new OrderNotPlacedException("Payment failed: the order for checkout " + id + " could not be placed");
        }
        if (checkout.total() <= 0) {
            throw new CheckoutNotReadyException("Checkout " + id + " is still being processed, pay it shortly");
        }
        Payment payment = payments.save(new Payment(id, checkout.customer(), checkout.total(), checkout.status()));
        log.info("Payment {} captured for checkout {}: {} from {} (order {})", payment.getId(), id,
            payment.getAmount(), payment.getCustomer(), checkout.status());
        return payment;
    }

    public List<Payment> recent() {
        return payments.findTop20ByOrderByIdDesc();
    }
}
