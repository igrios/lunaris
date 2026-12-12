package com.lunaris.ansenuza.infrastructure.web.controller;

import com.lunaris.ansenuza.application.usecase.ChatInboxService;
import java.security.Principal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/bot/monitor/conversations")
@RequiredArgsConstructor
public class ChatInboxController {
    private final ChatInboxService inbox;

    @PostMapping("/{id}/read")
    public ResponseEntity<Void> read(@PathVariable long id, @RequestParam long seen) {
        inbox.read(id, seen);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/phone/{phone}/read")
    public ResponseEntity<Void> readByPhone(@PathVariable String phone, @RequestParam long seen) {
        inbox.readByPhone(phone, seen);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/resolve")
    public ResponseEntity<Void> resolve(@PathVariable long id, @RequestParam(required = false) Long seen,
            Principal principal) {
        return resolution(inbox.resolve(id, seen, principal.getName()));
    }

    @PostMapping("/session/{id}/resolve")
    public ResponseEntity<Void> resolveSession(@PathVariable long id, Principal principal) {
        return resolution(inbox.resolveSession(id, principal.getName()));
    }

    private ResponseEntity<Void> resolution(boolean resolved) {
        return ResponseEntity.status(resolved ? 204 : 409).build();
    }

    @PostMapping("/{id}/reopen")
    public ResponseEntity<Void> reopen(@PathVariable long id) {
        inbox.reopen(id);
        return ResponseEntity.noContent().build();
    }
}
