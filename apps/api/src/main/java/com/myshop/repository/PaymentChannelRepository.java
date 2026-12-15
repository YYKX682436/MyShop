package com.myshop.repository;

import com.myshop.entity.PaymentChannel;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentChannelRepository extends JpaRepository<PaymentChannel, UUID> {

    List<PaymentChannel> findByIsDeletedOrderBySortOrderAsc(int isDeleted);

    List<PaymentChannel> findByEnabledAndIsDeletedOrderBySortOrderAsc(boolean enabled, int isDeleted);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    Optional<PaymentChannel> findById(UUID id);

    List<PaymentChannel> findByMethodGroupIdAndIsDeleted(UUID groupId, int isDeleted);

    Optional<PaymentChannel> findByChannelCodeAndIsDeleted(String channelCode, int isDeleted);
}
