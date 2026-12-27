package com.shivam.doctordesk.whatsapp.inbound;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Only the parts of the Meta webhook payload that the application uses.
 * Unknown fields (for example internal_1p_only_data or from_logical_id) are ignored.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WebhookPayload(List<Entry> entry) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Entry(List<Change> changes) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Change(String field, Value value) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Value(Metadata metadata, List<Contact> contacts, List<Message> messages, List<Status> statuses) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Metadata(@JsonProperty("phone_number_id") String phoneNumberId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Contact(Profile profile, @JsonProperty("wa_id") String waId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Profile(String name) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Message(String from, String id, String type, Text text, Interactive interactive, Button button) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Text(String body) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Interactive(String type,
                              @JsonProperty("button_reply") Reply buttonReply,
                              @JsonProperty("list_reply") Reply listReply) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Reply(String id, String title) {
    }

    /** Template quick-reply button response. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Button(String payload, String text) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Status(String id, String status, List<ErrorItem> errors) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ErrorItem(Integer code, String title, String message) {
    }
}
