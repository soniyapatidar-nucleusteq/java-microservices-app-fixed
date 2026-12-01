package com.example.shipping;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Books shipments for confirmed checkouts, one shipment per checkout. Every shipment looks each of its
 * items up in inventory-service, for the item's name and the warehouse bin to pick it from.
 *
 * While calls to inventory-service go through Resilience4j and it is unavailable, a shipment is not
 * refused: it is accepted as QUEUED, and booked by bookQueued() once inventory-service answers again.
 */
@Service
public class ShippingService {

    private static final Logger log = LoggerFactory.getLogger(ShippingService.class);

    private final ShipmentRepository shipments;
    private final InventoryClient inventory;

    public ShippingService(ShipmentRepository shipments, InventoryClient inventory) {
        this.shipments = shipments;
        this.inventory = inventory;
    }

    public Shipment book(ShipmentRequest request) {
        validate(request);
        if (shipments.existsByCheckoutId(request.checkoutId())) {
            throw new InvalidShipmentException("Checkout " + request.checkoutId() + " is already shipped");
        }
        Shipment shipment = new Shipment(request.checkoutId(), request.customer().trim(), request.address().trim(),
            basket(request.lines()));
        try {
            shipment.book(pickList(shipment));
        } catch (InventoryUnavailableException e) {
            if (!inventory.isResilience4j()) {
                throw e;
            }
            shipments.save(shipment);
            log.warn("Shipment {} for checkout {} QUEUED (fallback): {}. It is booked when inventory-service "
                + "answers again", shipment.getId(), shipment.getCheckoutId(), e.getMessage());
            return shipment;
        }
        shipments.save(shipment);
        log.info("Shipment {} booked for checkout {} to {}: {}", shipment.getId(), shipment.getCheckoutId(),
            shipment.getAddress(), shipment.getPickList());
        return shipment;
    }

    /** Every 10 s: books the QUEUED shipments, oldest first, until inventory-service is still unavailable. */
    @Scheduled(initialDelay = 10_000, fixedDelay = 10_000)
    public void bookQueued() {
        List<Shipment> queued = shipments.findTop20ByStatusOrderByIdAsc(Shipment.Status.QUEUED);
        if (queued.isEmpty() || !inventory.callsPermitted()) {
            return;
        }
        for (Shipment shipment : queued) {
            try {
                shipment.book(pickList(shipment));
            } catch (InventoryUnavailableException e) {
                return;  // still unavailable; pickList() has logged it
            } catch (RuntimeException e) {
                log.warn("Queued shipment {} for checkout {} could not be booked: {}", shipment.getId(),
                    shipment.getCheckoutId(), e.getMessage());
                continue;
            }
            shipments.save(shipment);
            log.info("Shipment {} booked for checkout {} to {} after waiting for inventory-service: {}",
                shipment.getId(), shipment.getCheckoutId(), shipment.getAddress(), shipment.getPickList());
        }
    }

    /** "B-02: 1 x Wireless Mouse; C-01: 2 x USB-C Hub", from inventory-service, one call per line. */
    private String pickList(Shipment shipment) {
        List<String> picks = new ArrayList<>();
        for (String line : shipment.getBasket().split(",")) {
            String[] parts = line.split("x");
            long itemId = Long.parseLong(parts[0]);
            InventoryClient.StockItem item = locate(shipment.getCheckoutId(), itemId);
            String bin = item.bin() == null || item.bin().isBlank() ? "no bin" : item.bin();
            picks.add(bin + ": " + parts[1] + " x " + item.name());
        }
        return String.join("; ", picks);
    }

    private InventoryClient.StockItem locate(Long checkoutId, long itemId) {
        try {
            return inventory.getItem(itemId);
        } catch (InventoryUnavailableException e) {
            if (inventory.isResilience4j()) {
                log.warn("Shipment for checkout {}: item {} could not be located: {}", checkoutId, itemId, e.getMessage());
            } else {
                log.error("Shipment for checkout {} not booked: {}", checkoutId, e.getMessage(), e);
            }
            throw e;
        }
    }

    public List<Shipment> recent() {
        return shipments.findTop20ByOrderByIdDesc();
    }

    private static String basket(List<ShipmentRequest.Line> lines) {
        StringBuilder text = new StringBuilder();
        for (ShipmentRequest.Line line : lines) {
            if (text.length() > 0) text.append(',');
            text.append(line.itemId()).append('x').append(line.quantity());
        }
        return text.toString();
    }

    private void validate(ShipmentRequest request) {
        if (request == null || request.customer() == null || request.customer().isBlank()) {
            throw new InvalidShipmentException("A shipment needs a customer");
        }
        if (request.checkoutId() == null) {
            throw new InvalidShipmentException("A shipment needs the checkout it delivers");
        }
        if (request.address() == null || request.address().isBlank()) {
            throw new InvalidShipmentException("A shipment needs a delivery address");
        }
        if (request.lines() == null || request.lines().isEmpty()) {
            throw new InvalidShipmentException("A shipment needs the checkout's basket lines");
        }
        for (ShipmentRequest.Line line : request.lines()) {
            if (line.itemId() == null || line.quantity() <= 0) {
                throw new InvalidShipmentException("Every basket line needs an item and at least one unit");
            }
        }
    }
}
