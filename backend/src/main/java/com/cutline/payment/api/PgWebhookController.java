package com.cutline.payment.api;

import com.cutline.payment.PgWebhookInbox;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * PG 웹훅 수신 (ADR-018). 적기만 하고 200을 돌려준다. 200이 아니면 토스는 1, 4, 16 … 4096분 간격으로 7번 다시 보낸다.
 * 처리할 수 없는 웹훅도 200이다: 다시 보내도 결과가 같으므로 재전송을 부를 이유가 없다.
 */
@RestController
class PgWebhookController {

    private final PgWebhookInbox inbox;

    PgWebhookController(PgWebhookInbox inbox) {
        this.inbox = inbox;
    }

    @PostMapping("/webhooks/pg")
    ResponseEntity<Void> receive(@RequestBody PgWebhookInbox.Webhook webhook) {
        inbox.record(webhook);
        return ResponseEntity.ok().build();
    }
}
