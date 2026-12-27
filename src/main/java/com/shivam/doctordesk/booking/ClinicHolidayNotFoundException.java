package com.shivam.doctordesk.booking;

/**
 * The clinic holiday id does not exist in the clinic (unknown id, or a
 * holiday of another clinic). Extends {@link IllegalArgumentException} like
 * {@link DoctorNotInClinicException}, while the admin API maps it to 404.
 */
public class ClinicHolidayNotFoundException extends IllegalArgumentException {

    public ClinicHolidayNotFoundException(String message) {
        super(message);
    }
}
