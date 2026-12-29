package com.lunaris.ansenuza.infrastructure.web.dto.billing;

import java.math.BigDecimal;
import java.util.List;

/** Vista completa del panel de Facturación: ingresos + pendientes + emitidas. */
public record BillingPanelView(
        BigDecimal ingresoHoy,
        long countHoy,
        BigDecimal ingresoMes,
        long countMes,
        List<PendingInvoiceRow> pendientes,
        List<IssuedInvoiceRow> emitidas
) {
    public BillingPanelView forPendingPeriod(String period) {
        if ("todos".equals(period)) return this;
        var month = java.time.YearMonth.parse(period);
        return new BillingPanelView(ingresoHoy, countHoy, ingresoMes, countMes, pendientes.stream()
                .filter(row -> row.travelDate() != null && month.equals(java.time.YearMonth.from(row.travelDate())))
                .toList(), emitidas);
    }

    public BillingPanelView forIssuedPeriod(String period) {
        if ("todos".equals(period)) return this;
        var month = java.time.YearMonth.parse(period);
        return new BillingPanelView(ingresoHoy, countHoy, ingresoMes, countMes, pendientes, emitidas.stream()
                .filter(row -> row.createdAt() != null && month.equals(java.time.YearMonth.from(row.createdAt())))
                .toList());
    }
}
