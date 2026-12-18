package ro.eldude.remotescreen;

/**
 * Protocolul v4 (Remote Screen 0.4).
 *
 * Telefonul tău -> Note 8: comenzi DataOutputStream.writeUTF:
 *   "V <protocol> <versiune>"      primul mesaj; Note 8 răspunde cu pachetul 'V'
 *   "W <hmac>"                     codul de împerechere (HMAC-SHA256(cod, nonce) în hex), dacă Note 8 îl cere
 *   "H hevc,avc"                   vreau video (ce știu să decodez, în ordinea preferinței)
 *   "O"                            fără video: doar controlul muzicii (notificarea)
 *   "Q 0" / "Q 1"                  prioritate: 0 = imagine, 1 = răspuns rapid
 *   "A"                            confirmare: un cadru video a ajuns
 *   "P"                            semnal de viață (la 2 s)
 *   "R"                            cere un cadru complet
 *   "Y <orice>"                    ping: Note 8 trimite înapoi pachetul 'Y' cu același text
 *   "D x,y" / "M x,y" / "U x,y"    atingere în timp real (0..1)
 *   "K BACK|HOME|RECENTS|VOLUP|VOLDOWN|WAKE|DIM 1|DIM 0"
 *   "T <text>"                     scrie textul în câmpul selectat pe Note 8 (îl înlocuiește)
 *   "E"                            Enter în câmpul selectat (doar Android 11+ pe Note 8)
 *   "CB <text>" / "CBON"           clipboard spre Note 8 / vreau clipboard-ul de pe Note 8
 *   "MC TOGGLE|PLAY|PAUSE|NEXT|PREV"  comenzi pentru muzica de pe Note 8
 *
 * Note 8 -> telefonul tău: pachete = int lungime + byte tip + date (lungime 0 = semnal de viață):
 *   'V'  int protocol, byte cere cod, 16 octeți nonce, UTF adresa Tailscale, UTF versiunea aplicației
 *   'X'  byte motiv + UTF mesaj (refuz: cod greșit / lipsă / versiune), apoi închide
 *   'C'  int lățime, int înălțime, byte codec      format video nou
 *   'S'  configurația codecului
 *   'F'  byte (1 = cadru complet) + date video
 *   'Y'  răspunsul la ping
 *   'M'  byte stare (0 pauză, 1 redă, 2 fără acces, 3 nimic nu redă) + UTF titlu + UTF artist + UTF aplicație
 *   'L'  UTF text: clipboard-ul de pe Note 8 s-a schimbat
 */
final class Proto {
    private Proto() {}

    /** Crește când se schimbă felul în care vorbesc telefoanele. Trebuie să fie la fel pe ambele. */
    static final int VERSION = 4;

    static final int TCP_PORT = 8767;
    static final int UDP_PORT = 8768;
    static final String BEACON = "RSCREEN3|";

    static final byte T_HELLO = 'V';
    static final byte T_REJECT = 'X';
    static final byte T_FORMAT = 'C';
    static final byte T_CONFIG = 'S';
    static final byte T_FRAME = 'F';
    static final byte T_PONG = 'Y';
    static final byte T_MEDIA = 'M';
    static final byte T_CLIP = 'L';

    static final byte REJECT_CODE_WRONG = 1;
    static final byte REJECT_CODE_NEEDED = 2;
    static final byte REJECT_VERSION = 3;

    static final byte CODEC_AVC = 0;
    static final byte CODEC_HEVC = 1;

    /** Latura scurtă a imaginii video; cealaltă urmează proporțiile ecranului. */
    static final int CAPTURE_SHORT_SIDE = 720;
    static final int CAPTURE_SHORT_SIDE_FAST = 540;
    static final int FPS = 30;

    // bitrate în biți/s; H.265 are nevoie de mai puțin pentru aceeași calitate
    static final int AVC_START = 2_500_000, AVC_MIN = 400_000, AVC_MAX = 6_000_000;
    static final int HEVC_START = 1_500_000, HEVC_MIN = 250_000, HEVC_MAX = 4_000_000;
    // modul „Răspuns”: mai puțin, ca să nu se adune cadre pe drum
    static final int AVC_START_FAST = 1_200_000, AVC_MAX_FAST = 2_500_000;
    static final int HEVC_START_FAST = 700_000, HEVC_MAX_FAST = 1_500_000;

    static final int MAX_IN_FLIGHT = 20;
    static final int MAX_IN_FLIGHT_FAST = 6;

    static final long PING_MS = 2000;
    /** Fără niciun semn atâta timp = legătura a căzut, ne reconectăm. */
    static final int TIMEOUT_MS = 7000;
}
