package com.mc.ide.util;

/** Human-readable exception text: message, else the simple class name. */
public final class ErrorText {

    private ErrorText() {
    }

    public static String describe(Exception e) {
        return describe((Throwable) e);
    }

    public static String describe(Throwable e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            message = e.getClass().getSimpleName();
        }
        return message;
    }
}
