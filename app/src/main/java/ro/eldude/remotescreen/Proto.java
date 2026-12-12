package ro.eldude.remotescreen;

/**
 * Wire protocol, one TCP connection per client.
 *
 * Host -> client: repeated frames, each = int length + JPEG bytes.
 * Client -> host: DataOutputStream.writeUTF commands:
 *   "G <durationMs> x,y;x,y;..."   gesture, coordinates normalised 0..1
 *   "K BACK" / "K HOME" / "K RECENTS" / "K VOLUP" / "K VOLDOWN" / "K WAKE"
 *
 * Discovery: host broadcasts "RSCREEN|<device name>" on UDP every 2 s.
 */
final class Proto {
    private Proto() {}

    static final int TCP_PORT = 8765;
    static final int UDP_PORT = 8766;
    static final String BEACON = "RSCREEN|";

    /** Width of the mirrored image; height follows the screen's aspect ratio. */
    static final int CAPTURE_WIDTH = 540;
    static final int JPEG_QUALITY = 60;
    static final long MIN_FRAME_INTERVAL_MS = 66; // ~15 fps max
}
