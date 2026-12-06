package com.app.service;

import com.app.dto.PageResponse;
import com.app.dto.notification.NotificationResponse;
import com.app.exception.ResourceNotFoundException;
import com.app.exception.UnauthorizedException;
import com.app.mapper.NotificationMapper;
import com.app.model.NotificationRecipient;
import com.app.model.User;
import com.app.repository.NotificationRecipientRepository;
import com.app.service.interfaces.NotificationInboxService;
import com.app.utils.AuthUserUtil;
import com.app.utils.PaginationUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional
public class NotificationInboxServiceImpl implements NotificationInboxService {
    private final NotificationRecipientRepository notificationRecipientRepository;
    private final AuthUserUtil authUserUtil;

    @Override
    @Transactional(readOnly = true)
    public PageResponse<NotificationResponse> getMyNotifications(Pageable pageable) {
        User currentUser = requireCurrentUser();
        Page<NotificationResponse> page = notificationRecipientRepository.findByUserOrderByCreatedAtDesc(currentUser, pageable)
                .map(NotificationMapper::toResponse);
        return PaginationUtil.createPageResponse(page);
    }

    @Override
    @Transactional(readOnly = true)
    public long getUnreadCount() {
        return notificationRecipientRepository.countByUserAndIsReadFalse(requireCurrentUser());
    }

    @Override
    public NotificationResponse markAsRead(Long recipientId) {
        User currentUser = requireCurrentUser();
        NotificationRecipient recipient = notificationRecipientRepository.findByIdAndUser(recipientId, currentUser)
                .orElseThrow(() -> new ResourceNotFoundException("Notification not found."));

        if (!recipient.isRead()) {
            recipient.setRead(true);
            recipient.setReadAt(LocalDateTime.now());
        }

        return NotificationMapper.toResponse(recipientRepositorySave(recipient));
    }

    @Override
    public void markAllAsRead() {
        User currentUser = requireCurrentUser();
        List<NotificationRecipient> unreadNotifications = notificationRecipientRepository.findByUserAndIsReadFalse(currentUser);
        if (unreadNotifications.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        unreadNotifications.forEach(recipient -> {
            recipient.setRead(true);
            recipient.setReadAt(now);
        });
        notificationRecipientRepository.saveAll(unreadNotifications);
    }

    private User requireCurrentUser() {
        User currentUser = authUserUtil.getCurrentUser();
        if (currentUser == null) {
            throw new UnauthorizedException("Authenticated user is required.");
        }
        return currentUser;
    }

    private NotificationRecipient recipientRepositorySave(NotificationRecipient recipient) {
        return notificationRecipientRepository.save(recipient);
    }
}
