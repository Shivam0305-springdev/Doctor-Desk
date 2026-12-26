package com.shivam.doctordesk.booking;

/**
 * The doctor is not an active doctor of the clinic (unknown doctor, a doctor
 * of another clinic, or deactivated). Extends {@link IllegalArgumentException}
 * so existing service callers keep working, while the admin API can map it to
 * 404 instead of a generic 400.
 */
public class DoctorNotInClinicException extends IllegalArgumentException {

    public DoctorNotInClinicException(String message) {
        super(message);
    }
}
