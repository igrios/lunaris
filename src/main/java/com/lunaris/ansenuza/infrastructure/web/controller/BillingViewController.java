package com.lunaris.ansenuza.infrastructure.web.controller;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.UUID;
import com.lunaris.ansenuza.application.usecase.InvoicePersistenceService;
import com.lunaris.ansenuza.domain.exception.DomainValidationException;
import com.lunaris.ansenuza.domain.exception.AgendaTripNotFoundException;
import com.lunaris.ansenuza.shared.ArgentinaTime;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.lunaris.ansenuza.application.usecase.GetBillingPanelUseCase;
import com.lunaris.ansenuza.application.usecase.IssueInvoiceUseCase;
import com.lunaris.ansenuza.domain.model.Invoice;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 🧾 Panel de Facturación: registro de ingresos diario/mensual, reservas con pago
 * confirmado pendientes de facturar (con CUIL calculado), y carga + envío del PDF por WhatsApp.
 */
@Controller
@RequestMapping("/facturacion")
@RequiredArgsConstructor
@Slf4j
public class BillingViewController {

    private final GetBillingPanelUseCase getBillingPanelUseCase;
    private final IssueInvoiceUseCase issueInvoiceUseCase;

    private final InvoicePersistenceService invoicePersistenceService;

    @GetMapping
    public String panel(@RequestParam(required = false) String periodo, Model model) {
        String currentMonth = YearMonth.from(ArgentinaTime.today()).toString();
        model.addAttribute("currentMonth", currentMonth);
        String period = validPeriod(periodo) ? periodo : "todos";
        model.addAttribute("period", period);
        var panel = getBillingPanelUseCase.execute();
        model.addAttribute("pendingMonths", panel.pendientes().stream()
                .filter(row -> row.travelDate() != null)
                .map(row -> YearMonth.from(row.travelDate()).toString()).distinct().sorted().toList());
        model.addAttribute("panel", panel.forPendingPeriod(period));
        return "facturacion";
    }

    @PostMapping("/reservas/{reservationId}/monto")
    public String updateAmount(@PathVariable UUID reservationId,
            @RequestParam BigDecimal monto,
            @RequestParam(defaultValue = "false") boolean parcial,
            @RequestParam(required = false) String periodo,
            RedirectAttributes redirectAttributes) {
        try {
            invoicePersistenceService.updateBillingAmount(reservationId, monto, parcial);
            redirectAttributes.addFlashAttribute("ok", "Monto y estado del saldo guardados.");
        } catch (DomainValidationException | AgendaTripNotFoundException e) {
            redirectAttributes.addFlashAttribute("error", e.getMessage());
        }
        return redirectToPanel(periodo, redirectAttributes);
    }

    private boolean validPeriod(String period) {
        return period != null && (period.equals("todos") || period.matches("[0-9]{4}-(0[1-9]|1[0-2])"));
    }

    private String redirectToPanel(String period, RedirectAttributes attributes) {
        if (validPeriod(period)) {
            attributes.addAttribute("periodo", period);
        }
        return "redirect:/facturacion";
    }

    /** Sirve la factura como PDF inline, independientemente del backend de almacenamiento. */
    @GetMapping("/invoices/{invoiceId}/pdf")
    public ResponseEntity<byte[]> downloadPdf(@PathVariable UUID invoiceId) {
        IssueInvoiceUseCase.InvoiceDocument document = issueInvoiceUseCase.download(invoiceId);
        String safeInvoiceNumber = document.invoiceNumber().replaceAll("[^A-Za-z0-9_-]", "_");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_PDF_VALUE)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"factura-" + safeInvoiceNumber + ".pdf\"")
                .body(document.content());
    }

    /** Sube el PDF de la factura de una reserva y la envía por WhatsApp. */
    @PostMapping("/emitir/{reservationId}")
    public String emitir(@PathVariable UUID reservationId,
            @RequestParam("pdf") MultipartFile pdf,
            @RequestParam BigDecimal montoPdf,
            @RequestParam(required = false) String periodo,
            RedirectAttributes redirectAttributes) {
        try {
            if (pdf == null || pdf.isEmpty()) {
                redirectAttributes.addFlashAttribute("error", "Tenés que adjuntar el PDF de la factura.");
                return redirectToPanel(periodo, redirectAttributes);
            }
            Invoice invoice = issueInvoiceUseCase.issue(reservationId, pdf.getBytes(), montoPdf);
            if (Boolean.TRUE.equals(invoice.getSentViaWhatsapp())) {
                redirectAttributes.addFlashAttribute("ok",
                        "Factura " + invoice.getInvoiceNumber() + " emitida y enviada por WhatsApp.");
            } else {
                redirectAttributes.addFlashAttribute("error",
                        "Factura " + invoice.getInvoiceNumber()
                                + " guardada, pero falló el envío por WhatsApp. Probá 'Reenviar'.");
            }
        } catch (Exception e) {
            log.error("Error al emitir la factura para la reserva {}", reservationId, e);
            redirectAttributes.addFlashAttribute("error", "No se pudo emitir la factura: " + e.getMessage());
        }
        return redirectToPanel(periodo, redirectAttributes);
    }

    /** Reenvía por WhatsApp una factura ya emitida. */
    @PostMapping("/reenviar/{invoiceId}")
    public String reenviar(@PathVariable UUID invoiceId,
            @RequestParam(required = false) String periodo, RedirectAttributes redirectAttributes) {
        try {
            Invoice invoice = issueInvoiceUseCase.resend(invoiceId);
            if (Boolean.TRUE.equals(invoice.getSentViaWhatsapp())) {
                redirectAttributes.addFlashAttribute("ok",
                        "Factura " + invoice.getInvoiceNumber() + " reenviada por WhatsApp.");
            } else {
                redirectAttributes.addFlashAttribute("error",
                        "No se pudo reenviar la factura " + invoice.getInvoiceNumber() + ".");
            }
        } catch (Exception e) {
            log.error("Error al reenviar la factura {}", invoiceId, e);
            redirectAttributes.addFlashAttribute("error", "No se pudo reenviar la factura: " + e.getMessage());
        }
        return redirectToPanel(periodo, redirectAttributes);
    }
}
