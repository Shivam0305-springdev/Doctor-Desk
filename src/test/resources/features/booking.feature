Feature: WhatsApp appointment booking
  As a patient of a clinic using Doctor Desk
  I want to book an appointment over WhatsApp
  So that I do not have to call reception

  Background:
    Given a clinic "Sunrise Clinic" with WhatsApp number id "phone-1"
    And the clinic has doctors "Dr. Rao" and "Dr. Mehta"
    And tomorrow has a window "10:00-11:00" with capacity 4 and 0 booked
    And a patient with phone "+919999999999" and no active appointment

  Scenario: Happy-path booking with multiple doctors
    When the patient sends "menu"
    Then the bot replies with the main menu
    And the conversation state is "IDLE"
    When the patient taps "book"
    Then the bot replies with a doctor list
    And the conversation state is "AWAITING_DOCTOR"
    When the patient selects doctor "Dr. Rao"
    Then the bot replies with a date list for today plus 6 days
    And the conversation state is "AWAITING_DATE"
    When the patient selects tomorrow from the date list
    Then the bot replies with available windows
    And the conversation state is "AWAITING_WINDOW"
    When the patient selects window "10:00-11:00"
    Then the bot asks to confirm the booking
    And the conversation state is "AWAITING_CONFIRM"
    When the patient confirms the booking
    Then an appointment is created with status "BOOKED_EXPECTED"
    And the window booked count is 1
    And the patient receives a booking confirmation with queue position 1
    And the conversation state is "BOOKED_EXPECTED"

  Scenario: Single-doctor clinic skips doctor selection
    Given the clinic has only one doctor "Dr. Rao"
    When the patient taps "book"
    Then the bot does not ask to choose a doctor
    And the bot replies with a date list for today plus 6 days
    And the conversation state is "AWAITING_DATE"

  Scenario: Window is full
    Given tomorrow window "10:00-11:00" is full
    And the patient has selected doctor "Dr. Rao" and tomorrow
    When the patient selects window "10:00-11:00"
    Then no appointment is created
    And the patient is told the window is full
    And the patient is offered other windows or dates

  Scenario: Already booked duplicate is rejected
    Given the patient already has an active appointment with "Dr. Rao" tomorrow
    And the patient has selected doctor "Dr. Rao" and tomorrow
    When the patient selects window "10:00-11:00" and confirms
    Then no second appointment is created
    And the patient is told they already have an appointment that day
    And the window booked count is unchanged

  Scenario: Stale or invalid button tap re-prompts current step
    Given the patient is in state "AWAITING_WINDOW"
    When the patient taps an unknown or stale window id
    Then the bot re-prompts window selection
    And the conversation state is "AWAITING_WINDOW"
    And no appointment is created
