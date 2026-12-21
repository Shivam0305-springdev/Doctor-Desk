package com.shivam.doctordesk.outbound.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * curl 'https://graph.facebook.com/<API_VERSION>/<WHATSAPP_BUSINESS_PHONE_NUMBER_ID>/messages' \
 * -H 'Content-Type: application/json' \
 * -H 'Authorization: Bearer <ACCESS_TOKEN>' \
 * -d '
 * {
 *   "messaging_product": "whatsapp",
 *   "recipient_type": "individual",
 *   "to": "<WHATSAPP_USER_PHONE_NUMBER>",
 *   "type": "text",
 *   "text": {
 *     "preview_url": <ENABLE_LINK_PREVIEW>,
 *     "body": "<BODY_TEXT>"
 *   }
 * }
 */
public record OutboundTextMessage(
        @JsonProperty("messaging_product") @NotBlank String messagingProduct,
        @JsonProperty("recipient_type") @NotBlank String recipientType,
        @NotBlank String to,
        @NotBlank String type,
        @NotNull @Valid TextBody text
) {
    public OutboundTextMessage(String to, String body, boolean previewUrl) {
        this("whatsapp", "individual", to, "text", new TextBody(previewUrl, body));
    }

    public record TextBody(
            @JsonProperty("preview_url") boolean previewUrl,
            @NotBlank String body
    ) {}
}
