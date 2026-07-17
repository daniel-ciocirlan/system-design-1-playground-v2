package com.rockthecode.ticketing.repository;

import org.jdbi.v3.core.Handle;

/** SQL only. Webhook registration is seed/admin work for now; delivery reads join it directly. */
public final class WebhookRepository {

    public long insert(Handle handle, long partnerId, String url, String secret) {
        return handle.createQuery("""
                        insert into partner_webhooks (partner_id, url, secret)
                        values (:partnerId, :url, :secret)
                        returning id
                        """)
                .bind("partnerId", partnerId)
                .bind("url", url)
                .bind("secret", secret)
                .mapTo(Long.class)
                .one();
    }
}
