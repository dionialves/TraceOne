package br.com.scriptping.fiber;

@FunctionalInterface
public interface OnuChangeSession {
    void change(String pon, String number, String serial, String mac, String description) throws Exception;

    final class SafeFailure extends java.io.IOException {
        public SafeFailure(String message) {
            super(message);
        }
    }

    @FunctionalInterface
    interface Work {
        void run(OnuChangeSession session) throws Exception;
    }
}
