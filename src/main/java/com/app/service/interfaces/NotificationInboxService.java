package com.app.service.interfaces;

import com.app.dto.PageResponse;
import com.app.dto.notification.NotificationResponse;
import org.springframework.data.domain.Pageable;

public interface NotificationInboxService {
    PageResponse<NotificationResponse> getMyNotifications(Pageable pageable);

    long getUnreadCount();

    NotificationResponse markAsRead(Long recipientId);

    void markAllAsRead();
}
