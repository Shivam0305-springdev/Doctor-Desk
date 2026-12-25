Feature: Human handoff, emergency, and menu reset
  Anything the bot cannot handle goes to a human, never a guess.
  The bot gives no medical advice.

  Background:
    Given a clinic "Sunrise Clinic" with WhatsApp number id "phone-1"
    And the clinic has only one doctor "Dr. Rao"
    And a patient with phone "+919999999999" and no active appointment

  Scenario: Unrecognised free text hands off to human
    When the patient sends "my knee has been hurting since Monday, what should I take?"
    Then the conversation state is "HUMAN_HANDOFF"
    And the patient is told reception will reply
    And the bot gives no medical advice

  Scenario: Unsupported media hands off to human
    When the patient sends an image message
    Then the conversation state is "HUMAN_HANDOFF"

  Scenario: Bot stays silent during handoff
    Given the patient is in state "HUMAN_HANDOFF"
    When the patient sends "hello? anyone there?"
    Then the bot sends no reply

  Scenario: Menu exits handoff
    Given the patient is in state "HUMAN_HANDOFF"
    When the patient sends "menu"
    Then the conversation state is not "HUMAN_HANDOFF"
    And the bot replies with the main menu

  Scenario: Handoff times out after 12 hours
    Given the patient is in state "HUMAN_HANDOFF"
    And 13 hours have passed since handoff started
    When the patient taps "book"
    Then the bot does not ask to choose a doctor
    And the conversation state is "AWAITING_DATE"

  Scenario: Reception command hands off
    When the patient sends "reception"
    Then the conversation state is "HUMAN_HANDOFF"
    And the patient is told reception will reply

  Scenario: Emergency keyword short-circuits
    When the patient sends an emergency keyword message
    Then the bot replies telling the patient to call emergency services
    And no booking flow is started
    And the bot gives no medical advice

  Scenario: Emergency keyword wins mid-booking
    Given the patient is in state "AWAITING_WINDOW"
    When the patient sends an emergency keyword message
    Then the bot replies telling the patient to call emergency services

  Scenario: Booking flow resets after 30 minutes idle
    Given the patient is in state "AWAITING_WINDOW"
    And 31 minutes have passed since the last inbound message
    When the patient selects window "10:00-11:00"
    Then the booking flow starts again from the beginning
