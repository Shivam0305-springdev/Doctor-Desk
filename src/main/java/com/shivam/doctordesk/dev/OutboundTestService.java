package com.shivam.doctordesk.dev;

import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;


/**
 * Local-only sender used by OutboundTestController. Production sending goes through whatsapp.outbound.OutboundMessenger.
 */
@Profile("dev")
@Service
public class OutboundTestService {

    private final RestClient restClient;

    @Value("${wa.verify-token}")
    private String verifyToken;

    public OutboundTestService(RestClient.Builder restClientBuilder
    , @Value("${wa.api-version}") String apiVersion, @Value("${wa.business_phn_no_id}") String businessPhnNoId) {
        this.restClient = restClientBuilder
                .baseUrl("https://graph.facebook.com/"+apiVersion+"/"+businessPhnNoId+"/messages")
                .build();
    }

    public ResponseEntity<Void> sendOutboundMessage(String message){
        OutboundTextMessage outboundTextMessage =
                new OutboundTextMessage("919883146865",
                        "Hello sir! I am your personal assistant for all medical needs from Doctor Desk", false);


     return this.restClient
                .post()
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer EAARRdlEIZA0gBTZAZC67Hv8tHAJAAZBVMdcZCdqcTlUm19RYdcGdmLLSEb4pMLnR2mLCtAvSSy6EGFlyndMVXBZAl6kefQV9b2IQdxc9K2I96FskgREmfAkFZCngSqTMiNphEtLx4h2tRnnM7KyvPRUITaBYZCIjMRuQV9mqZCUQpegkia6RDjY0ZA1Xxwy0rA5L3JqbA0aztorhULcZCK54RmbfwCn40powQUjqSelaEwX7AzCPffGZBDo5QGZAUC8tVawa9sctOKsJF2T8KfFOyisnlIZAfZCL3dr4r3xoQZDZD")
                .body(outboundTextMessage)
                .retrieve()
                .toBodilessEntity();


    }
}
