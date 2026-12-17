package com.phonewhisperer;

import android.graphics.Bitmap;

/** Something that turns a prompt into the next action. */
public interface Brain {
    String name();
    /** True when the brain can look at a screenshot as well as the element list. */
    boolean seesImages();
    String complete(String system, String user, Bitmap screenshot) throws Exception;
}
