package com.shivam.doctordesk.booking;

/**
 * The schedule template id does not exist in the clinic (unknown id, or a
 * template of another clinic). Extends {@link IllegalArgumentException} like
 * {@link DoctorNotInClinicException}, while the admin API maps it to 404.
 */
public class ScheduleTemplateNotFoundException extends IllegalArgumentException {

    public ScheduleTemplateNotFoundException(String message) {
        super(message);
    }
}
