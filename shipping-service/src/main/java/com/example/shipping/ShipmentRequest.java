package com.example.shipping;

import java.util.List;

/** A delivery for one confirmed checkout: who it is for, where it goes, and the basket lines. */
public record ShipmentRequest(Long checkoutId, String customer, String address, List<Line> lines) {

    /** One basket line: an inventory item and how many units of it. */
    public record Line(Long itemId, int quantity) {}
}
