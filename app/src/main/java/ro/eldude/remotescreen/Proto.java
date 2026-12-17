package ro.eldude.remotescreen;

/**
 * Protocolul, o conexiune TCP per telefon care controlează.
 *
 * Note 8 -> telefonul tău: cadre repetate, fiecare = int lungime + JPEG.
 *   Lungime 0 = semnal de viață (la 2 s când nu se schimbă nimic pe ecran).
 * Telefonul tău -> Note 8: comenzi DataOutputStream.writeUTF:
 *   "A"                            confirmare: cadrul a ajuns și a fost afișat
 *   "P"                            semnal de viață (la 2 s)
 *   "D x,y" / "M x,y" / "U x,y"    atingere în timp real: apăsare / mișcare / ridicare (0..1)
 *   "G <durationMs> x,y;x,y;..."   gest întreg (vechi, păstrat pentru compatibilitate)
 *   "K BACK" / "K HOME" / "K RECENTS" / "K VOLUP" / "K VOLDOWN" / "K WAKE"
 *   "K DIM 1" / "K DIM 0"          ecranul Note 8 la luminozitate minimă / înapoi
 *
 * Note 8 trimite cadrul următor doar dacă are cel mult MAX_IN_FLIGHT neconfirmate,
 * așa că pe un Wi-Fi lent nu se adună imagini vechi.
 *
 * Găsire: Note 8 anunță "RSCREEN|<nume>" pe UDP la 2 s.
 */
final class Proto {
    private Proto() {}

    static final int TCP_PORT = 8765;
    static final int UDP_PORT = 8766;
    static final String BEACON = "RSCREEN|";

    /** Lățimea imaginii oglindite; înălțimea urmează proporțiile ecranului. */
    static final int CAPTURE_WIDTH = 540;
    /** Calitatea JPEG pornește de aici și se adaptează la viteza Wi-Fi-ului. */
    static final int JPEG_QUALITY = 60;
    static final int JPEG_QUALITY_MIN = 25;
    static final int JPEG_QUALITY_MAX = 70;
    static final long MIN_FRAME_INTERVAL_MS = 50; // ~20 imagini/s maxim
    static final int MAX_IN_FLIGHT = 2;

    static final long PING_MS = 2000;
    /** Fără niciun semn atâta timp = legătura a căzut, ne reconectăm. */
    static final int TIMEOUT_MS = 7000;
}
