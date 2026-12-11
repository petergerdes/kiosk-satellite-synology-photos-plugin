// SPDX-License-Identifier: GPL-3.0-only
package io.github.petergerdes.kiosk.synology;

import java.util.Map;

/** Shared photo and video layout modes configured by the {@code fit} setting. */
enum PhotoLayout {
    FIT("Fit whole photo"),
    BLUR("Fit with blurred background"),
    FILL("Fill screen");

    final String setting;

    PhotoLayout(String setting) {
        this.setting = setting;
    }

    static PhotoLayout fromSettings(Map<String, Object> settings) {
        return fromSetting(settings == null ? null : settings.get("fit"));
    }

    static PhotoLayout fromSetting(Object value) {
        if (FILL.setting.equals(value)) return FILL;
        if (BLUR.setting.equals(value)) return BLUR;
        return FIT;
    }
}
