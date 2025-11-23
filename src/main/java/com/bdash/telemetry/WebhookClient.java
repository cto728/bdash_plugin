package com.bdash.telemetry;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import javax.inject.Inject;
import javax.inject.Singleton;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Simple HTTP client for sending JSON payloads to the BDash webhook.
 *
 * This class wraps OkHttp and provides a method to POST arbitrary objects
 * as JSON. It accepts an optional Authorization header for future use,
 * though the BDash integration currently uses query‑parameter tokens.
 */
@Singleton
public class WebhookClient
{
    private static final Logger log = LoggerFactory.getLogger(WebhookClient.class);
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private final OkHttpClient http;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();

    @Inject
    public WebhookClient(OkHttpClient http)
    {
        this.http = http;
    }

    /**
     * Sends the given payload as JSON to the specified URL. If authHeader
     * is non‑null and non‑blank it will be included as the Authorization header.
     *
     * @param url the destination URL
     * @param authHeader optional Authorization header value
     * @param payload the payload object to JSON encode
     */
    public void send(String url, String authHeader, Object payload)
    {
        if (url == null || url.isEmpty()) {
            log.warn("Webhook URL is empty; skipping send");
            return;
        }

        try {
            String json = gson.toJson(payload);
            RequestBody body = RequestBody.create(JSON, json);
            Request.Builder rb = new Request.Builder().url(url).post(body);
            if (authHeader != null && !authHeader.isBlank())
            {
                rb.header("Authorization", authHeader);
            }
            rb.header("User-Agent", "RuneLite-BDashTelemetry/1.0");
            rb.header("Content-Type", "application/json");

            log.info("Sending webhook to {} payload={}", url, json);
            http.newCall(rb.build()).enqueue(new Callback()
            {
                @Override public void onFailure(Call call, java.io.IOException e) {
                    log.error("Webhook send failed: {}", e.getMessage());
                }
                @Override public void onResponse(Call call, Response response) {
                    log.info("Webhook response: HTTP {}", response.code());
                    response.close();
                }
            });
        } catch (Exception ex) {
            log.error("Webhook send threw exception: {}", ex.toString());
        }
    }
}
