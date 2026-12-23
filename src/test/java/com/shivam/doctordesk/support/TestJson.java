package com.shivam.doctordesk.support;

import com.shivam.doctordesk.common.JsonSupport;

import tools.jackson.databind.json.JsonMapper;

public final class TestJson {

    private TestJson() {
    }

    public static JsonSupport support() {
        return new JsonSupport(JsonMapper.builder().build());
    }
}
