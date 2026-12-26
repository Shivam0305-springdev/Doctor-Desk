package com.shivam.doctordesk.admin;

/** The clinic in the admin API path does not exist or is not active; mapped to 404. */
public class ClinicNotFoundException extends IllegalArgumentException {

    public ClinicNotFoundException(String message) {
        super(message);
    }
}
