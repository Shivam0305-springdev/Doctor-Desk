package com.shivam.doctordesk.booking;

/**
 * No unavailability with that id exists in the clinic. Extends
 * {@link IllegalArgumentException} so existing service callers keep working,
 * while the admin API can map it to 404 instead of a generic 400. The clinic
 * scoping is deliberate: a record belonging to another clinic is reported as
 * not found, never leaked across clinics.
 */
public class UnavailabilityNotFoundException extends IllegalArgumentException {

    public UnavailabilityNotFoundException(String message) {
        super(message);
    }
}
