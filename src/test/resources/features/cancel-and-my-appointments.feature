Feature: Cancel and my appointments
  Global commands work in every state.

  Background:
    Given a clinic "Sunrise Clinic" with WhatsApp number id "phone-1"
    And the clinic has only one doctor "Dr. Rao"
    And tomorrow has a window "10:00-11:00" with capacity 4 and 0 booked
    And a patient with phone "+919999999999"

  Scenario: My appointments lists active booking
    Given the patient already has an active appointment with "Dr. Rao" tomorrow
    When the patient sends "my appointments"
    Then the bot lists the appointment with doctor, date and window
    And the bot offers a cancel option for that appointment

  Scenario: My appointments with no booking
    Given the patient has no active appointment
    When the patient sends "my appointments"
    Then the bot says there are no upcoming appointments
    And the bot offers to start a booking

  Scenario: Cancel returns the seat
    Given the patient already has an active appointment with "Dr. Rao" tomorrow
    When the patient sends "my appointments"
    And the patient confirms cancellation for that appointment
    Then the appointment status is "CANCELLED"
    And the window booked count is 0
    And the patient receives a cancellation confirmation

  Scenario: Cancel command id format
    Given the patient already has an active appointment with "Dr. Rao" tomorrow
    When the patient taps the cancel button for that appointment
    Then the inbound command id starts with "cancelyes_"
    And the appointment status is "CANCELLED"

  Scenario: Cancelling twice does not double-return the seat
    Given the patient already has an active appointment with "Dr. Rao" tomorrow
    When the patient confirms cancellation for that appointment
    And the patient confirms cancellation for that appointment again
    Then the window booked count is 0
    And no error is shown to the patient
