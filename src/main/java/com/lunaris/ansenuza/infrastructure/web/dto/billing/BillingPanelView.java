package com.lunaris.ansenuza.infrastructure.web.dto.billing;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** Vista completa del panel de Facturación: ingresos + pendientes + emitidas. */
public record BillingPanelView(
        BigDecimal ingresoHoy,
        long countHoy,
        BigDecimal ingresoMes,
        long countMes,
        List<PendingInvoiceRow> pendientes,
        List<IssuedInvoiceRow> emitidas
) {
    public record MonthOption(String value, String label) {
        private static final DateTimeFormatter FORMAT =
                DateTimeFormatter.ofPattern("MMMM yyyy", Locale.forLanguageTag("es-AR"));

        public static MonthOption from(String value) {
            return new MonthOption(value, YearMonth.parse(value).format(FORMAT));
        }
    }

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
