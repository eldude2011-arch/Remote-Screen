package ro.eldude.remotescreen;

/**
 * Protocolul v3 (Remote Screen 0.3): video H.265 / H.264 în loc de poze JPEG.
 * O conexiune TCP per telefon care controlează.
 *
 * Telefonul tău -> Note 8: comenzi DataOutputStream.writeUTF:
 *   "H hevc,avc"                   primul mesaj: ce video știe să decodeze (în ordinea preferinței)
 *   "A"                            confirmare: un cadru video a ajuns
 *   "P"                            semnal de viață (la 2 s)
 *   "R"                            cere un cadru complet (după o pierdere / decodor nou)
 *   "D x,y" / "M x,y" / "U x,y"    atingere în timp real: apăsare / mișcare / ridicare (0..1)
 *   "K BACK" / "K HOME" / "K RECENTS" / "K VOLUP" / "K VOLDOWN" / "K WAKE"
 *   "K DIM 1" / "K DIM 0"          ecranul Note 8 la luminozitate minimă / înapoi
 *
 * Note 8 -> telefonul tău: pachete = int lungime + byte tip + date (lungime 0 = semnal de viață):
 *   'C'  int lățime, int înălțime, byte codec (0 = H.264, 1 = H.265)   format nou
 *   'S'  configurația codecului (SPS/PPS)
 *   'F'  byte (1 = cadru complet) + date video
 *
 * Fluxul: Note 8 ține cel mult MAX_IN_FLIGHT cadre neconfirmate; dacă rămâne în urmă
 * aruncă ce s-a adunat, cere un cadru complet și scade calitatea (bitrate-ul).
 *
 * Găsire: Note 8 anunță "RSCREEN3|<nume>" pe UDP la 2 s.
 * Portul și anunțul sunt altele decât la 0.2, ca versiunile vechi să nu se încurce cu cea nouă.
 */
final class Proto {
    private Proto() {}

    static final int TCP_PORT = 8767;
    static final int UDP_PORT = 8768;
    static final String BEACON = "RSCREEN3|";

    static final byte T_FORMAT = 'C';
    static final byte T_CONFIG = 'S';
    static final byte T_FRAME = 'F';

    static final byte CODEC_AVC = 0;
    static final byte CODEC_HEVC = 1;

    /** Latura scurtă a imaginii video; cealaltă urmează proporțiile ecranului. */
    static final int CAPTURE_SHORT_SIDE = 720;
    static final int FPS = 30;

    // bitrate în biți/s; H.265 are nevoie de mai puțin pentru aceeași calitate
    static final int AVC_START = 2_500_000, AVC_MIN = 400_000, AVC_MAX = 6_000_000;
    static final int HEVC_START = 1_500_000, HEVC_MIN = 250_000, HEVC_MAX = 4_000_000;

    static final int MAX_IN_FLIGHT = 20;

    static final long PING_MS = 2000;
    /** Fără niciun semn atâta timp = legătura a căzut, ne reconectăm. */
    static final int TIMEOUT_MS = 7000;
}
