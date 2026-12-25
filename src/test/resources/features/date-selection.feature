Feature: Date selection
  Patients can pick a date from a WhatsApp list or type it.
  Typed dates are parsed by DateInput; unreadable dates re-prompt
  instead of handing off to a human.

  Background:
    Given a clinic "Sunrise Clinic" with WhatsApp number id "phone-1"
    And the clinic has only one doctor "Dr. Rao"
    And a patient with phone "+919999999999" and no active appointment
    And the patient is in state "AWAITING_DATE"

  Scenario: Select date from list
    When the patient selects tomorrow from the date list
    Then the bot replies with available windows
    And the conversation state is "AWAITING_WINDOW"

  Scenario Outline: Typed date is understood
    When the patient sends "<text>"
    Then the selected date is <offset> day(s) from today
    And the conversation state is "AWAITING_WINDOW"

    Examples:
      | text  | offset |
      | kal   | 1      |
      | today | 0      |

  # NOTE: "25/12" and "25 Dec" examples depend on the run date;
  # pin the clock in step definitions (fixed Clock) before enabling:
  # | 25/12  | (depends on fixed today) |
  # | 25 Dec | (depends on fixed today) |

  Scenario: Unreadable date re-prompts instead of handoff
    When the patient sends "sometime next week maybe"
    Then the bot asks for the date again
    And the conversation state is "AWAITING_DATE"
    And the conversation is not handed off to a human

  Scenario: Past date is rejected
    When the patient sends a date in the past
    Then the bot asks for a valid upcoming date
    And the conversation state is "AWAITING_DATE"
