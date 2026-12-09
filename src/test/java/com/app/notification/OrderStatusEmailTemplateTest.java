package com.app.notification;

import com.app.enums.OrderProcessingStatus;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ORD-07 review low, EMAIL-01: the order-status e-mail's progress strip (rendered with the real template). A CANCELLED or
 * RETURNED order is closed: no strip, its own wording.
 */
class OrderStatusEmailTemplateTest {

    private static MailMessage render(OrderProcessingStatus status) {
        List<MailMessage> sent = new ArrayList<>();
        EmailSamples.service(sent).notifyCustomerOnOrderStatusChange(EmailSamples.status(status));
        assertThat(sent).hasSize(1);
        return sent.get(0);
    }

    /** The state of each segment of the strip, in order. */
    private static List<String> steps(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("data-step=\"(\\w+)\"").matcher(html);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    @Test
    void aReturnedOrderShowsNoStrip_likeACancelledOne_andItsOwnWording() {
        MailMessage returned = render(OrderProcessingStatus.RETURNED);
        assertThat(steps(returned.html())).isEmpty();
        assertThat(returned.html()).contains("Your return is complete.").contains("Returned").contains("PB-20261209-K7Q2M")
                .doesNotContain("Your order has arrived.").doesNotContain("Your order was cancelled.");
        assertThat(returned.subject()).isEqualTo("Your order PB-20261209-K7Q2M was returned");
        MailMessage cancelled = render(OrderProcessingStatus.CANCELLED);
        assertThat(steps(cancelled.html())).isEmpty();
        assertThat(cancelled.html()).contains("Your order was cancelled.");
    }

    @Test
    void theOpenStatusesShowTheirStep() {
        assertThat(steps(render(OrderProcessingStatus.PENDING).html())).containsExactly("current", "todo", "todo", "todo");
        assertThat(steps(render(OrderProcessingStatus.PACKING).html())).containsExactly("done", "current", "todo", "todo");
        assertThat(steps(render(OrderProcessingStatus.OUT_FOR_DELIVERY).html())).containsExactly("done", "done", "current", "todo");
        MailMessage delivered = render(OrderProcessingStatus.DELIVERED);
        assertThat(steps(delivered.html())).containsExactly("done", "done", "done", "current");
        assertThat(delivered.html()).contains("Your order has arrived.").doesNotContain("Your return is complete.");
        assertThat(delivered.subject()).isEqualTo("Your order PB-20261209-K7Q2M has been delivered");
    }
}
