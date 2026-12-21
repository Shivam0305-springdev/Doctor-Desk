//package com.shivam.doctordesk.metaConfig;
//
//import com.shivam.doctordesk.metaConfig.controller.WhatsAppWebhook;
//import org.junit.jupiter.api.Disabled;
//import org.junit.jupiter.api.Test;
//import org.springframework.beans.factory.annotation.Autowired;
//import org.springframework.boot.test.context.SpringBootTest;
//import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
//import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
//import org.springframework.test.web.servlet.MockMvc;
//
//import java.nio.charset.StandardCharsets;
//import java.util.HexFormat;
//
//import javax.crypto.Mac;
//import javax.crypto.spec.SecretKeySpec;
//
//import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
//import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
//import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
//
//@AutoConfigureMockMvc
//@WebMvcTest(WhatsAppWebhook.class)
//@Disabled
//class WhatsAppWebhookIT {
//
//    @Autowired
//    private MockMvc mockMvc;
//
//    @Test
//    void applicationContextLoads() {
//    }
//
//    @Test
//    void validVerifyTokenReturnsChallenge() throws Exception {
//        mockMvc.perform(get("/webhook")
//                        .param("hub.mode", "subscribe")
//                        .param("hub.verify_token", "test-verification-token")
//                        .param("hub.challenge", "12345"))
//                .andExpect(status().isOk())
//                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("12345"));
//    }
//
//    @Test
//    void wrongVerifyTokenIsForbidden() throws Exception {
//        mockMvc.perform(get("/webhook")
//                        .param("hub.mode", "subscribe")
//                        .param("hub.verify_token", "wrong-token")
//                        .param("hub.challenge", "12345"))
//                .andExpect(status().isForbidden());
//    }
//
//    // Verify that a callback signed by Meta reaches the webhook successfully.
//    @Test
//    void validWebhookSignatureReturnsOk() throws Exception {
//        String body = "{\"test\":\"hello\"}";
//        mockMvc.perform(post("/webhook")
//                        .header("X-Hub-Signature-256", sign(body))
//                        .contentType("application/json")
//                        .content(body))
//                .andExpect(status().isOk());
//    }
//
//    // Missing signatures must be rejected before the callback is processed.
//    @Test
//    void missingWebhookSignatureReturnsForbidden() throws Exception {
//        mockMvc.perform(post("/webhook")
//                        .contentType("application/json")
//                        .content("{\"test\":\"hello\"}"))
//                .andExpect(status().isForbidden());
//    }
//
//    private String sign(String body) throws Exception {
//        Mac mac = Mac.getInstance("HmacSHA256");
//        mac.init(new SecretKeySpec("test-app-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
//        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
//    }
//}
