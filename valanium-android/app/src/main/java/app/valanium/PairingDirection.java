package app.valanium;

/** Preview only. The core independently validates the invitation and both account roles. */
enum PairingDirection {
    FROM_PC, TO_PC;

    static boolean shortCode(String value) {
        return value.matches("[a-zA-Z]{4}-?[0-9]{4}");
    }

    static boolean online(String value) {
        return value.matches("valanium-pair:v3-(offer|receive):[a-fA-F0-9]{96}");
    }

    static boolean isInvitation(String value) {
        return value != null && value.length() <= 2048 && (shortCode(value) || online(value)
                || value.startsWith("valanium-pair:v2-offer:") || value.startsWith("valanium-pair:v2:"));
    }

    static PairingDirection resolve(boolean signedIn, String value) {
        if (!isInvitation(value)) return null;
        if (shortCode(value)) return signedIn ? TO_PC : FROM_PC;
        boolean pcSignedIn = value.startsWith("valanium-pair:v2-offer:") || value.startsWith("valanium-pair:v3-offer:");
        if (signedIn == pcSignedIn) return null;
        return pcSignedIn ? FROM_PC : TO_PC;
    }
}
