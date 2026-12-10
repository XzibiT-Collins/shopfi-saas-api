package com.app.notification;

import com.app.enums.OrderProcessingStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * EMAIL-01: the wording of the order-status e-mail for each {@link OrderProcessingStatus}: subject, eyebrow, icon, headline,
 * body, the status shown in the panel, and the progress strip (Placed, Packing, On its way, Delivered). A closed order
 * (CANCELLED, RETURNED) has no strip. Only what the order event carries is used: the order number and the store's name
 * (no tracking number or delivery estimate exists for an order).
 */
public record OrderStatusCopy(String subject, String eyebrow, String glyph, String headline, String lead, String statusLabel,
                              int step) {

    /** One segment of the progress strip; {@code state} is {@code done}, {@code current} or {@code todo}. */
    public record Step(String label, String state) {
    }

    static final List<String> STEPS = List.of("Placed", "Packing", "On its way", "Delivered");

    public static OrderStatusCopy of(OrderProcessingStatus status, String orderNumber, String storeName) {
        String n = "#" + orderNumber;
        if (status == null) { // no status on the event: a neutral update, no strip
            return new OrderStatusCopy("Update on your order " + orderNumber, "Order update", "i", "There is news about your order.",
                    "Your order " + n + " has been updated. Open it to see the latest.", "Updated", -1);
        }
        return switch (status) {
            case PENDING -> new OrderStatusCopy("We've received your order " + orderNumber, "Order update", "✓",
                    "We’ve got your order.",
                    "Your order " + n + " has been received and is waiting to be prepared. We’ll let you know as soon as it moves.",
                    "Order placed", 0);
            case PACKING -> new OrderStatusCopy("Your order " + orderNumber + " is being packed", "Order update", "↻",
                    "Your order is being packed.",
                    "Good news: " + storeName + " is packing your order " + n + ". It will be on its way soon.",
                    "Packing", 1);
            case OUT_FOR_DELIVERY -> new OrderStatusCopy("Your order " + orderNumber + " is out for delivery", "Order update", "→",
                    "Good things are on their way.",
                    "Your order " + n + " is out for delivery. Please make sure someone is available to receive it.",
                    "Out for delivery", 2);
            case DELIVERED -> new OrderStatusCopy("Your order " + orderNumber + " has been delivered", "Order update", "✓",
                    "Your order has arrived.",
                    "Your order " + n + " has been delivered. We hope you love it. Thank you for shopping with " + storeName + ".",
                    "Delivered", 3);
            case CANCELLED -> new OrderStatusCopy("Your order " + orderNumber + " was cancelled", "Order update", "×",
                    "Your order was cancelled.",
                    "Your order " + n + " has been cancelled. If you have already paid or have a question about it, please contact "
                            + storeName + ".",
                    "Cancelled", -1);
            case RETURNED -> new OrderStatusCopy("Your order " + orderNumber + " was returned", "Order update", "↺",
                    "Your return is complete.",
                    "Your order " + n + " has been marked as returned. If a refund is due, " + storeName + " will confirm it with you.",
                    "Returned", -1);
        };
    }

    /** The progress strip, empty for a closed order. */
    public List<Step> steps() {
        List<Step> out = new ArrayList<>();
        if (step < 0) {
            return out;
        }
        for (int i = 0; i < STEPS.size(); i++) {
            out.add(new Step(STEPS.get(i), i < step ? "done" : i == step ? "current" : "todo"));
        }
        return out;
    }

    /** The strip as one line of the text part, e.g. "Progress: Placed, Packing, On its way (now), Delivered". */
    public String progressText() {
        StringBuilder b = new StringBuilder("Progress: ");
        List<Step> steps = steps();
        for (int i = 0; i < steps.size(); i++) {
            b.append(i == 0 ? "" : ", ").append(steps.get(i).label()).append(steps.get(i).state().equals("current") ? " (now)" : "");
        }
        return b.toString();
    }
}
