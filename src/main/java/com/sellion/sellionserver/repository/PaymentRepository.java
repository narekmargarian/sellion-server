package com.sellion.sellionserver.repository;

import com.sellion.sellionserver.entity.Payment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, Long> {
    List<Payment> findAllByInvoiceId(Long invoiceId);
    List<Payment> findAllByInvoiceIdIn(java.util.Collection<Long> invoiceIds);
    List<Payment> findAllByPaymentDateBetween(java.time.LocalDateTime start, java.time.LocalDateTime end);
}
