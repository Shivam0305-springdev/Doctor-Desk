package com.shivam.doctordesk.support;

import java.util.List;
import java.util.Map;

import com.shivam.doctordesk.whatsapp.outbound.OutMsg;

/**
 * Reads the parts of an {@link OutMsg} that tests assert on, without depending on message copy.
 */
@SuppressWarnings("unchecked")
public final class OutMsgs {

    private OutMsgs() {
    }

    /** Body text of a text or interactive message. */
    public static String body(OutMsg msg) {
        Map<String, Object> content = msg.content();
        if (content.containsKey("text")) {
            return (String) ((Map<String, Object>) content.get("text")).get("body");
        }
        Map<String, Object> interactive = (Map<String, Object>) content.get("interactive");
        return (String) ((Map<String, Object>) interactive.get("body")).get("text");
    }

    /** Reply-button ids or list-row ids, in display order. Empty for plain text messages. */
    public static List<String> optionIds(OutMsg msg) {
        Map<String, Object> interactive = (Map<String, Object>) msg.content().get("interactive");
        if (interactive == null) {
            return List.of();
        }
        Map<String, Object> action = (Map<String, Object>) interactive.get("action");
        if (action.containsKey("buttons")) {
            return ((List<Map<String, Object>>) action.get("buttons")).stream()
                    .map(b -> (String) ((Map<String, Object>) b.get("reply")).get("id"))
                    .toList();
        }
        List<Map<String, Object>> sections = (List<Map<String, Object>>) action.get("sections");
        return ((List<Map<String, Object>>) sections.get(0).get("rows")).stream()
                .map(r -> (String) r.get("id"))
                .toList();
    }

    /** List-row titles, in display order. Empty for non-list messages. */
    public static List<String> optionTitles(OutMsg msg) {
        Map<String, Object> interactive = (Map<String, Object>) msg.content().get("interactive");
        if (interactive == null) {
            return List.of();
        }
        Map<String, Object> action = (Map<String, Object>) interactive.get("action");
        if (!action.containsKey("sections")) {
            return List.of();
        }
        List<Map<String, Object>> sections = (List<Map<String, Object>>) action.get("sections");
        return ((List<Map<String, Object>>) sections.get(0).get("rows")).stream()
                .map(r -> (String) r.get("title"))
                .toList();
    }

    /** Ids from every message in a reply batch, flattened. */
    public static List<String> allOptionIds(List<OutMsg> msgs) {
        return msgs.stream().flatMap(m -> optionIds(m).stream()).toList();
    }
}
