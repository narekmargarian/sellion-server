package com.sellion.sellionserver.controller;

import com.sellion.sellionserver.dto.ApiResponse;
import com.sellion.sellionserver.entity.*;
import com.sellion.sellionserver.repository.OrderRepository;
import com.sellion.sellionserver.repository.ProductRepository;
import com.sellion.sellionserver.repository.ReturnOrderRepository;
import com.sellion.sellionserver.services.StockService;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;


@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class SyncController {

    private final OrderRepository orderRepository;
    private final ReturnOrderRepository returnOrderRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final ProductRepository productRepository;
    private final OrderSyncService orderSyncService;

    private static final Logger log = LoggerFactory.getLogger(SyncController.class);
    private static final DateTimeFormatter ANDROID_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @PostMapping("/orders/sync")
    public ResponseEntity<ApiResponse<Map<String, Object>>> syncOrders(@RequestBody List<Order> orders) {
        if (orders == null || orders.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.ok("Список пуст", Map.of("status", "empty")));
        }

        int savedCount = 0;
        int duplicateCount = 0;
        int errorCount = 0;
        List<String> errorMessages = new ArrayList<>();

        // ОПТИМИЗАЦИЯ 2026: Предварительная загрузка цен (Ваша логика сохранена)
        Set<Long> allProductIds = orders.stream()
                .filter(o -> o.getItems() != null)
                .flatMap(o -> o.getItems().keySet().stream())
                .collect(Collectors.toSet());

        Map<Long, BigDecimal> purchasePrices = productRepository.findAllById(allProductIds).stream()
                .collect(Collectors.toMap(
                        Product::getId,
                        p -> p.getPurchasePrice() != null ? p.getPurchasePrice() : BigDecimal.ZERO,
                        (existing, replacement) -> existing
                ));

        for (Order order : orders) {
            try {
                // 1. Валидация входных данных (Ваша логика)
                if (order.getShopName() == null || order.getItems() == null || order.getItems().isEmpty()) {
                    errorCount++;
                    errorMessages.add("Заказ без данных магазина или товаров (AndroidID: " + order.getAndroidId() + ")");
                    continue;
                }

                // 2. Проверка на дубликат (Ваша логика)
                if (order.getAndroidId() != null && orderRepository.existsByAndroidId(order.getAndroidId())) {
                    duplicateCount++;
                    continue;
                }

                // 3. Подготовка данных (Даты и Себестоимость)
                order.setCreatedAt(parseAndroidDate(order.getCreatedAt() != null ? order.getCreatedAt().toString() : null));

                BigDecimal totalOrderPurchaseCost = BigDecimal.ZERO;
                for (Map.Entry<Long, Integer> item : order.getItems().entrySet()) {
                    BigDecimal price = purchasePrices.getOrDefault(item.getKey(), BigDecimal.ZERO);
                    totalOrderPurchaseCost = totalOrderPurchaseCost.add(price.multiply(BigDecimal.valueOf(item.getValue())));
                }

                // Используем BigDecimal для точности (Ваше исправление)
                order.setPurchaseCost(totalOrderPurchaseCost.setScale(2, RoundingMode.HALF_UP));
                order.setTotalPurchaseCost(totalOrderPurchaseCost.setScale(2, RoundingMode.HALF_UP));

                // 4. ГЛАВНОЕ: Вызов сервиса (Атомарно)
                orderSyncService.processOrderFromAndroid(order);
                savedCount++;

            } catch (Exception e) {
                errorCount++;
                String androidId = (order.getAndroidId() != null) ? order.getAndroidId() : "unknown";
                log.error("Ошибка синхронизации заказа [{}]: {}", androidId, e.getMessage());
                errorMessages.add("Заказ " + androidId + ": " + e.getMessage());
            }
        }

        // 5. Уведомление через WebSocket
        if (savedCount > 0) {
            Map<String, Object> wsPayload = Map.of(
                    "message", "Новые заказы: " + savedCount,
                    "count", savedCount,
                    "timestamp", LocalDateTime.now().toString()
            );
            messagingTemplate.convertAndSend("/topic/new-order", (Object) wsPayload);
        }

        // 6. Итоговый ответ
        Map<String, Object> resultData = Map.of(
                "saved", savedCount,
                "duplicates", duplicateCount,
                "errors", errorCount,
                "errorDetails", errorMessages
        );

        String finalStatus = errorCount == 0 ? "success" : (savedCount > 0 ? "partial_success" : "failed");
        return ResponseEntity.ok(ApiResponse.ok("Обработка завершена. Статус: " + finalStatus, resultData));
    }

    @PostMapping("/returns/sync")
    public ResponseEntity<ApiResponse<Map<String, Object>>> syncReturns(@RequestBody List<ReturnOrder> returns) {
        if (returns == null || returns.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.ok("Список пуст", Map.of("status", "empty")));
        }

        int savedCount = 0;
        int duplicateCount = 0;
        int errorCount = 0;
        List<String> errorMessages = new ArrayList<>();

        // Предварительная загрузка цен всех товаров из пачки возвратов одним SQL-запросом
        Set<Long> allReturnProductIds = returns.stream()
                .filter(r -> r.getItems() != null)
                .flatMap(r -> r.getItems().keySet().stream())
                .collect(Collectors.toSet());

        Map<Long, BigDecimal> productPrices = productRepository.findAllById(allReturnProductIds).stream()
                .collect(Collectors.toMap(
                        Product::getId,
                        p -> p.getPrice() != null ? p.getPrice() : BigDecimal.ZERO,
                        (existing, replacement) -> existing
                ));

        for (ReturnOrder ret : returns) {
            try {
                // Проверка на дубликат возврата
                if (ret.getAndroidId() != null && returnOrderRepository.existsByAndroidId(ret.getAndroidId())) {
                    duplicateCount++;
                    continue;
                }

                ret.setId(null);
                ret.setStatus(ReturnStatus.DRAFT);

                if (ret.getCreatedAt() == null) {
                    ret.setCreatedAt(LocalDateTime.now());
                }

                // Расчет суммы возврата из кэша без лишних запросов к БД
                BigDecimal total = BigDecimal.ZERO;
                if (ret.getItems() != null) {
                    for (Map.Entry<Long, Integer> entry : ret.getItems().entrySet()) {
                        BigDecimal price = productPrices.getOrDefault(entry.getKey(), BigDecimal.ZERO);
                        total = total.add(price.multiply(BigDecimal.valueOf(entry.getValue())));
                    }
                }
                ret.setTotalAmount(total.setScale(2, RoundingMode.HALF_UP));



                returnOrderRepository.save(ret);
                savedCount++;
            } catch (Exception e) {
                errorCount++;
                String androidId = (ret.getAndroidId() != null) ? ret.getAndroidId() : "unknown";
                log.error("Ошибка синхронизации возврата [{}]: {}", androidId, e.getMessage());
                errorMessages.add("Возврат " + androidId + ": " + e.getMessage());
            }
        }

        Map<String, Object> resultData = Map.of(
                "saved", savedCount,
                "duplicates", duplicateCount,
                "errors", errorCount,
                "errorDetails", errorMessages
        );

        String finalStatus = errorCount == 0 ? "success" : (savedCount > 0 ? "partial_success" : "failed");
        return ResponseEntity.ok(ApiResponse.ok("Обработка возвратов завершена. Статус: " + finalStatus, resultData));
    }


    @GetMapping("/orders/manager/{managerId}/current-month")
    public ResponseEntity<List<Order>> getOrdersByManagerCurrentMonth(@PathVariable String managerId) {
        // Берем диапазон с начала текущего года, чтобы заказы точно не терялись
        LocalDateTime start = LocalDate.now().withDayOfYear(1).atStartOfDay();
        LocalDateTime end = LocalDateTime.now().plusDays(1); // до конца текущего дня
        return ResponseEntity.ok(orderRepository.findByManagerIdAndCreatedAtBetween(managerId, start, end));
    }

    @GetMapping("/returns/manager/{managerId}/current-month")
    public ResponseEntity<List<ReturnOrder>> getReturnsByManagerCurrentMonth(@PathVariable String managerId) {
        LocalDateTime start = LocalDate.now().withDayOfYear(1).atStartOfDay();
        LocalDateTime end = LocalDateTime.now().plusDays(1);
        return ResponseEntity.ok(returnOrderRepository.findByManagerIdAndCreatedAtBetween(managerId, start, end));
    }

    private BigDecimal calculatePurchaseCost(Map<Long, Integer> items) {
        if (items == null || items.isEmpty()) return BigDecimal.ZERO;

        List<Product> products = productRepository.findAllById(items.keySet());
        BigDecimal totalCost = BigDecimal.ZERO;

        for (Product p : products) {
            Integer qty = items.get(p.getId());
            if (qty != null) {
                BigDecimal pPrice = Optional.ofNullable(p.getPurchasePrice()).orElse(BigDecimal.ZERO);
                totalCost = totalCost.add(pPrice.multiply(BigDecimal.valueOf(qty)));
            }
        }
        return totalCost.setScale(2, RoundingMode.HALF_UP);
    }

    private LocalDateTime parseAndroidDate(String dateStr) {
        if (dateStr == null || dateStr.isEmpty()) return LocalDateTime.now();
        try {
            if (dateStr.contains("T")) return LocalDateTime.parse(dateStr);
            return LocalDateTime.parse(dateStr, ANDROID_DATE_FORMAT);
        } catch (Exception e) {
            log.warn("Ошибка даты {}, ставим сейчас", dateStr);
            return LocalDateTime.now();
        }
    }
}


