package com.jcraft.jsch;

/**
 * JSch's authenticators and partial-success exception are package private.
 * Observe their typed outcomes on this session only. No protocol handling,
 * password copies or global JSch configuration changes.
 */
public final class CandyWakeAuth implements Logger {
    private boolean partial;
    private boolean password;
    private boolean publicKey;

    public void attach(Session session) {
        session.setLogger(this);
        session.setConfig("userauth.password", Password.class.getName());
        session.setConfig("userauth.publickey", PublicKey.class.getName());
    }

    @Override public boolean isEnabled(int level) { return false; }
    @Override public void log(int level, String message) { }

    public boolean isMultiFactor() { return partial; }
    public boolean usedPassword() { return password; }
    public boolean usedPublicKey() { return publicKey; }

    public static final class Password extends UserAuthPassword {
        @Override public boolean start(Session session) throws Exception {
            CandyWakeAuth result = (CandyWakeAuth) session.getLogger();
            try {
                result.password = super.start(session);
                return result.password;
            } catch (JSchPartialAuthException next) {
                result.partial = true;
                throw next;
            }
        }
    }

    public static final class PublicKey extends UserAuthPublicKey {
        @Override public boolean start(Session session) throws Exception {
            CandyWakeAuth result = (CandyWakeAuth) session.getLogger();
            try {
                result.publicKey = super.start(session);
                return result.publicKey;
            } catch (JSchPartialAuthException next) {
                result.partial = true;
                throw next;
            }
        }
    }
}
