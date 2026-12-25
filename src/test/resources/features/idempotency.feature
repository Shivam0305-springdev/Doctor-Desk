Feature: Webhook idempotency
  Meta may deliver the same webhook more than once.
  Inbound dedup is by wamid (UNIQUE + ON CONFLICT DO NOTHING);
  outbound sends use idempotency key "<inbound wamid>:<index>".

  Background:
    Given a clinic "Sunrise Clinic" with WhatsApp number id "phone-1"
    And the clinic has only one doctor "Dr. Rao"
    And tomorrow has a window "10:00-11:00" with capacity 4 and 0 booked
    And a patient with phone "+919999999999" and no active appointment

  Scenario: Duplicate webhook delivery is processed once
    Given the patient has confirmed a booking for tomorrow window "10:00-11:00"
    When the same confirmation webhook is delivered again with the same wamid
    Then only one appointment exists for the patient
    And the window booked count is 1
    And only one booking confirmation message is sent

  Scenario: Duplicate menu webhook does not double-send
    When the patient sends "menu" with wamid "wamid.1"
    And the same message is delivered again with wamid "wamid.1"
    Then the bot sends the menu reply only once

  Scenario: Outbound replay skips existing idempotency keys
    Given an outbound message exists with idempotency key "wamid.1:0" and status "SENT"
    When outbound sending is retried for inbound wamid "wamid.1"
    Then no second Graph API call is made for index 0
