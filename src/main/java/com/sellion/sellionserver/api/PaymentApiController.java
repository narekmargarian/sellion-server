package com.sellion.sellionserver.api;

import com.sellion.sellionserver.dto.PaymentRequest;
import com.sellion.sellionserver.entity.Client;
import com.sellion.sellionserver.entity.Invoice;
import com.sellion.sellionserver.entity.Payment;
import com.sellion.sellionserver.repository.ClientRepository;
import com.sellion.sellionserver.repository.InvoiceRepository;
import com.sellion.sellionserver.repository.PaymentRepository;
import com.sellion.sellionserver.services.FinanceService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/payments")
@RequiredArgsConstructor
@Slf4j
public class PaymentApiController {

    private final PaymentRepository paymentRepository;
    private final InvoiceRepository invoiceRepository;
    private final FinanceService financeService;
    private final ClientRepository clientRepository;

    @PostMapping("/invoice/{id}/tax-number")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<?> updateTaxInvoiceNumber(@PathVariable Long id, @RequestBody Map<String, String> payload) {
        Invoice invoice = invoiceRepository.findById(id).orElse(null);
        if (invoice == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Счет не найден"));
        }
        String taxNum = payload.get("taxInvoiceNumber");
        invoice.setTaxInvoiceNumber(taxNum != null ? taxNum.trim() : "");
        invoiceRepository.save(invoice);

        return ResponseEntity.ok(Map.of(
                "message", "Номер фактуры сохранен",
                "taxInvoiceNumber", invoice.getTaxInvoiceNumber()
        ));
    }

    @PostMapping("/invoice/{id}/offset-return")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<?> offsetReturnOnInvoice(@PathVariable Long id, @RequestBody Map<String, Object> payload) {
        Invoice invoice = invoiceRepository.findById(id).orElse(null);
        if (invoice == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Счет не найден"));
        }

        if (payload.get("amount") == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Введите сумму возврата"));
        }

        BigDecimal offsetAmount = new BigDecimal(payload.get("amount").toString()).setScale(2, RoundingMode.HALF_UP);
        if (offsetAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "Сумма возврата должна быть больше 0"));
        }

        BigDecimal currentPaid = Optional.ofNullable(invoice.getPaidAmount()).orElse(BigDecimal.ZERO);
        BigDecimal remaining = invoice.getTotalAmount().subtract(currentPaid);

        if (offsetAmount.compareTo(remaining) > 0) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Сумма возврата (" + offsetAmount + ") превышает остаток по счету (" + remaining + ")"));
        }

        // Записываем платеж-зачет по счету для прозрачности, но долг клиента в таблице clients НЕ трогаем
        Payment payment = new Payment();
        payment.setInvoiceId(id);
        payment.setAmount(offsetAmount);
        String userComment = payload.get("comment") != null ? payload.get("comment").toString().trim() : "";
        payment.setComment(userComment.isEmpty() ? "Зачет возврата" : "Зачет возврата: " + userComment);
        payment.setPaymentDate(LocalDateTime.now());
        paymentRepository.save(payment);

        BigDecimal newPaid = currentPaid.add(offsetAmount);
        invoice.setPaidAmount(newPaid);
        invoice.setStatus(newPaid.compareTo(invoice.getTotalAmount()) >= 0 ? "PAID" : "PARTIAL");
        invoiceRepository.save(invoice);

        log.info("Зачет возврата по счету {}: сумма {} (баланс клиента не изменен)", id, offsetAmount);
        return ResponseEntity.ok(Map.of("message", "Возврат успешно зачтен в счет"));
    }


    @PostMapping("/register-batch")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<?> registerBatchPayment(@RequestBody Map<String, Object> payload) {
        List<?> rawIds = (List<?>) payload.get("invoiceIds");
        if (rawIds == null || rawIds.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Не выбрано ни одного счета"));
        }

        BigDecimal totalPayAmount = new BigDecimal(payload.get("amount").toString()).setScale(2, RoundingMode.HALF_UP);
        String comment = payload.get("comment") != null ? payload.get("comment").toString() : "";

        if (totalPayAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return ResponseEntity.badRequest().body(Map.of("error", "Сумма оплаты должна быть больше 0"));
        }

        List<Long> ids = rawIds.stream().map(id -> Long.valueOf(id.toString())).toList();
        List<Invoice> invoices = invoiceRepository.findAllById(ids);
        invoices.sort(Comparator.comparing(Invoice::getCreatedAt)); // Закрываем от старых к новым

        BigDecimal remainingToDistribute = totalPayAmount;

        for (Invoice inv : invoices) {
            if (remainingToDistribute.compareTo(BigDecimal.ZERO) <= 0) break;

            BigDecimal paid = Optional.ofNullable(inv.getPaidAmount()).orElse(BigDecimal.ZERO);
            BigDecimal invDebt = inv.getTotalAmount().subtract(paid);
            if (invDebt.compareTo(BigDecimal.ZERO) <= 0) continue;

            BigDecimal payForThis = remainingToDistribute.min(invDebt);

            Payment payment = new Payment();
            payment.setInvoiceId(inv.getId());
            payment.setAmount(payForThis);
            payment.setComment(comment);
            payment.setPaymentDate(LocalDateTime.now());
            Payment savedPayment = paymentRepository.save(payment);

            BigDecimal newPaid = paid.add(payForThis);
            inv.setPaidAmount(newPaid);
            inv.setStatus(newPaid.compareTo(inv.getTotalAmount()) >= 0 ? "PAID" : "PARTIAL");
            invoiceRepository.save(inv);

            String docLabel = (inv.getTaxInvoiceNumber() != null && !inv.getTaxInvoiceNumber().isBlank())
                    ? "Фактура " + inv.getTaxInvoiceNumber() + " (" + inv.getInvoiceNumber() + ")"
                    : inv.getInvoiceNumber();

            // Защита от ухода долга клиента в минус при наличии возвратов
            BigDecimal balanceDelta = calculateSafeBalanceDelta(inv.getClientId(), payForThis);
            if (balanceDelta.compareTo(BigDecimal.ZERO) > 0) {
                financeService.registerOperation(
                        inv.getClientId(),
                        "PAYMENT",
                        balanceDelta,
                        savedPayment.getId(),
                        "Оплата по счету " + docLabel + (comment.isEmpty() ? "" : " (" + comment + ")"),
                        inv.getShopName()
                );
            }

            remainingToDistribute = remainingToDistribute.subtract(payForThis);
        }

        return ResponseEntity.ok(Map.of("message", "Оплата успешно проведена"));
    }

    @PostMapping("/register")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<?> registerPayment(@Valid @RequestBody PaymentRequest request) {

        Long invoiceId = request.getInvoiceId();
        BigDecimal paymentAmount = request.getAmount().setScale(2, RoundingMode.HALF_UP);
        String comment = request.getComment() != null ? request.getComment() : "";

        Invoice invoice = invoiceRepository.findById(invoiceId).orElse(null);
        if (invoice == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Счет №" + invoiceId + " не найден в системе."));
        }

        BigDecimal currentDebt = invoice.getTotalAmount().subtract(
                Optional.ofNullable(invoice.getPaidAmount()).orElse(BigDecimal.ZERO)
        );

        if (paymentAmount.compareTo(currentDebt) > 0) {
            log.warn("Попытка оплаты сверх долга: Счет {}, Долг {}, Оплата {}", invoiceId, currentDebt, paymentAmount);
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Сумма платежа (" + paymentAmount + ") превышает остаток долга (" + currentDebt + ")"));
        }

        // 1. Создание записи о платеже
        Payment payment = new Payment();
        payment.setInvoiceId(invoiceId);
        payment.setAmount(paymentAmount);
        payment.setComment(comment);
        payment.setPaymentDate(LocalDateTime.now());
        Payment savedPayment = paymentRepository.save(payment);

        // 2. Обновление статуса счета
        BigDecimal newPaidAmount = Optional.ofNullable(invoice.getPaidAmount()).orElse(BigDecimal.ZERO).add(paymentAmount);
        invoice.setPaidAmount(newPaidAmount);

        if (newPaidAmount.compareTo(invoice.getTotalAmount()) >= 0) {
            invoice.setStatus("PAID");
        } else if (newPaidAmount.compareTo(BigDecimal.ZERO) > 0) {
            invoice.setStatus("PARTIAL");
        } else {
            invoice.setStatus("UNPAID");
        }
        invoiceRepository.save(invoice);

        // 3. Регистрация финансовой операции с защитой от ухода в минус при наличии возвратов
        String docLabel = (invoice.getTaxInvoiceNumber() != null && !invoice.getTaxInvoiceNumber().isBlank())
                ? "Фактура " + invoice.getTaxInvoiceNumber() + " (" + invoice.getInvoiceNumber() + ")"
                : invoice.getInvoiceNumber();

        BigDecimal safeDelta = calculateSafeBalanceDelta(invoice.getClientId(), paymentAmount);
        if (safeDelta.compareTo(BigDecimal.ZERO) > 0) {
            financeService.registerOperation(
                    invoice.getClientId(),
                    "PAYMENT",
                    safeDelta,
                    savedPayment.getId(),
                    "Оплата по счету " + docLabel + (comment.isEmpty() ? "" : " (" + comment + ")"),
                    invoice.getShopName()
            );
        }

        log.info("Успешная оплата: счет {}, сумма {}", invoiceId, paymentAmount);

        Map<String, Object> responseData = Map.of(
                "newInvoiceStatus", invoice.getStatus(),
                "remainingDebt", invoice.getTotalAmount().subtract(newPaidAmount).setScale(2, RoundingMode.HALF_UP),
                "message", "Платеж успешно зарегистрирован"
        );

        return ResponseEntity.ok(responseData);
    }

    private BigDecimal calculateSafeBalanceDelta(Long clientId, BigDecimal paymentAmount) {
        if (clientId == null) return paymentAmount;
        Client client = clientRepository.findById(clientId).orElse(null);
        if (client == null || client.getDebt() == null) return paymentAmount;
        if (client.getDebt().compareTo(BigDecimal.ZERO) <= 0) return BigDecimal.ZERO;
        return paymentAmount.min(client.getDebt());
    }
}
