// Test unitario local (host) de la lógica pura: empaquetado PCM, acumulador
// fraccional y parseo/selección UAC1/UAC2. Se compila con clang sin Android/JNI.
//
// El test FreeDSP reconstruye el blob de configuración a partir de la topología
// REAL reportada por el dispositivo (35d8:1496, config descriptor 422 bytes):
//   iface 0 (AC, UAC2): CS9(OUT) -> IT1(USB streaming,bCSourceID=9,2ch)
//                       -> FU2(bSourceID=1) -> OT3(Headset 0x0402,bSourceID=2,bCSourceID=9)
//                       CS10(MIC) -> IT4(mic,bCSourceID=10,1ch) -> FU5(bSourceID=4)
//                       -> OT6(USB streaming,bSourceID=5,bCSourceID=10)
//   iface 1 (AS OUT, bTerminalLink=1, EP 0x01 OUT iso attr=0x0D bi=1 HS):
//                       alt1 fmt(subslot=2,bits=16,mp=192), alt2(3,24,288), alt3(4,32,384)
//   iface 2 (AS IN mic, EP 0x81 IN, 1ch)
// (No se dispone del hex crudo exacto; se reconstruye fielmente la estructura.)
#include "toff_pure.h"
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <initializer_list>

static int g_fails = 0;
static void check(const char *name, int cond) {
    if (cond) printf("OK   %s\n", name);
    else { g_fails++; printf("FAIL %s\n", name); }
}

static void test_packing_s24_3le() {
    int32_t s = (int32_t)0x12345600; /* 24-bit 0x123456 left-aligned (dr_flac v<<8) */
    uint8_t out[3];
    toff_pack_sample(s, TOFF_FMT_S24_3LE, out);
    check("S24_3LE byte0=0x56", out[0] == 0x56);
    check("S24_3LE byte1=0x34", out[1] == 0x34);
    check("S24_3LE byte2=0x12", out[2] == 0x12);
}

static void test_packing_s32_le() {
    int32_t s = (int32_t)0x12345678;
    uint8_t out[4];
    toff_pack_sample(s, TOFF_FMT_S32_LE, out);
    check("S32_LE LE order", out[0] == 0x78 && out[1] == 0x56 && out[2] == 0x34 && out[3] == 0x12);
}

static void test_packing_s16_le() {
    int32_t s = (int32_t)0x12340000; /* 16-bit left-aligned (dr_flac v<<16) */
    uint8_t out[2];
    toff_pack_sample(s, TOFF_FMT_S16_LE, out);
    check("S16_LE byte0=0x34", out[0] == 0x34);
    check("S16_LE byte1=0x12", out[1] == 0x12);
}

static void test_pack_frames() {
    int32_t frames[4] = { 0x00000100, 0x0000FF00, 0x7FFF0000, (int32_t)0x80000000 };
    uint8_t dst[16];
    int n = toff_pack_frames(frames, 2, 2, TOFF_FMT_S24_3LE, dst, sizeof(dst));
    check("pack_frames 2f/2ch S24 = 12 bytes", n == 12);
    int n2 = toff_pack_frames(frames, 2, 2, TOFF_FMT_S32_LE, dst, 4);
    check("pack_frames cap insuficiente = -1", n2 == -1);
}

static void test_accumulator() {
    ToffFrameAccumulator a; toff_acc_init(&a);
    long total = 0;
    for (int i = 0; i < 1000; i++) total += toff_acc_take(&a, 44.1);
    check("accumulator 44.1kHz*1000ms = 44100", total == 44100);
    toff_acc_init(&a); total = 0;
    for (int i = 0; i < 1000; i++) total += toff_acc_take(&a, 96.0);
    check("accumulator 96kHz*1000ms = 96000", total == 96000);
    toff_acc_init(&a); total = 0;
    for (int i = 0; i < 500; i++) total += toff_acc_take(&a, 192.0);
    check("accumulator 192kHz*500ms = 96000", total == 96000);
}

/* ---- Test UAC2 FreeDSP (35d8:1496): topología REAL de salida vs micrófono ---- */
static void test_freedsp_uac2() {
    uint8_t b[512];
    int p = 0;
    auto app = [&](std::initializer_list<int> bytes) {
        for (int v : bytes) b[p++] = (uint8_t)v;
    };

    /* Config header (9). wTotalLength se parchea al final. */
    app({9, 0x02});
    int wTotalPos = p; app({0, 0});
    app({3, 1, 0, 0x80, 0xFA}); /* nIfaces=3, configValue=1, iConfig, bmAttr, bMaxPower */

    /* Interface 0: AudioControl, UAC2 (proto 0x20). */
    app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x20, 0});

    /* AC Header (CS_INTERFACE 0x01, 9B): bcdADC=0x0200, bCategory=0x02,
     * wTotalLength=90 (suma de entidades AC), bmControls=0. */
    app({9, 0x24, 0x01, 0x00, 0x02, 0x02, 0x5A, 0x00, 0x00});

    /* Clock Source 9 (8B): bClockID=9 (ruta SALIDA). */
    app({8, 0x24, 0x0A, 9, 0x01, 0x07, 0x00, 0x00});

    /* Input Terminal 1 (17B): USB streaming 0x0101, bCSourceID=9, 2ch. */
    app({17, 0x24, 0x02, 1, 0x01, 0x01, 0x00, 9, 2, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00});

    /* Feature Unit 2 (9B): bUnitID=2, bSourceID=1 (alimentado por IT1). */
    app({9, 0x24, 0x06, 2, 1, 1, 0x03, 0x02, 0x02});

    /* Output Terminal 3 (12B): Headset 0x0402, bSourceID=2, bCSourceID=9. */
    app({12, 0x24, 0x03, 3, 0x02, 0x04, 0x00, 2, 9, 0x00, 0x00, 0x00});

    /* Clock Source 10 (8B): ruta MICRÓFONO. */
    app({8, 0x24, 0x0A, 10, 0x01, 0x07, 0x00, 0x00});

    /* Input Terminal 4 (17B): mic 0x0201, bCSourceID=10, 1ch. */
    app({17, 0x24, 0x02, 4, 0x01, 0x02, 0x00, 10, 1, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00});

    /* Feature Unit 5 (7B): bUnitID=5, bSourceID=4 (del micrófono). */
    app({7, 0x24, 0x06, 5, 4, 1, 0x03});

    /* Output Terminal 6 (12B): USB streaming 0x0101, bSourceID=5, bCSourceID=10. */
    app({12, 0x24, 0x03, 6, 0x01, 0x01, 0x00, 5, 10, 0x00, 0x00, 0x00});

    /* Interface 1: AudioStreaming OUT (alt 1/2/3). Cada alt:
     * Interface(9) + AS_GENERAL(7, bTerminalLink=1) + FORMAT_TYPE_I(6) + EP OUT iso(9). */
    auto asOutAlt = [&](int alt, int subslot, int bits, int maxPkt) {
        app({9, 0x04, 1, alt, 1, 0x01, 0x02, 0x20, 0});          /* Interface AS OUT */
        app({7, 0x24, 0x01, 1, 0x00, 0x00, 0x00});               /* AS_GENERAL bTerminalLink=1 */
        app({6, 0x24, 0x02, 0x01, subslot, bits});               /* FORMAT_TYPE_I */
        app({9, 0x05, 0x01, 0x0D, maxPkt & 0xFF, (maxPkt >> 8) & 0xFF, 1, 0, 0}); /* EP OUT iso */
    };
    asOutAlt(1, 2, 16, 192);
    asOutAlt(2, 3, 24, 288);
    asOutAlt(3, 4, 32, 384);

    /* Interface 2: AudioStreaming IN (micrófono), alt1, EP 0x81 IN. */
    app({9, 0x04, 2, 1, 1, 0x01, 0x02, 0x20, 0});
    app({7, 0x24, 0x01, 6, 0x00, 0x00, 0x00});               /* AS_GENERAL bTerminalLink=6 */
    app({6, 0x24, 0x02, 0x01, 2, 16});                       /* FORMAT_TYPE_I 16-bit */
    app({9, 0x05, 0x81, 0x05, 12, 0x00, 1, 0, 0});           /* EP IN iso (mic) */

    int total = p;
    b[wTotalPos] = (uint8_t)(total & 0xFF);
    b[wTotalPos + 1] = (uint8_t)((total >> 8) & 0xFF);

    ToffUsbAudioInfo info;
    toff_parse_uac(b, total, &info);

    check("FreeDSP valid", info.valid != 0);
    check("FreeDSP isUac2==1", info.isUac2 == 1);
    check("FreeDSP audioControlIface==0", info.audioControlIface == 0);
    check("FreeDSP asOutIface==1", info.asOutIface == 1);
    check("FreeDSP streamingIface==1", info.streamingIface == 1);
    check("FreeDSP asTerminalLink==1", info.asTerminalLink == 1);
    check("FreeDSP clockSourceId==9 (no 10 del mic)", info.clockSourceId == 9);
    check("FreeDSP featureUnitId==2 (no 5 del mic)", info.featureUnitId == 2);

    /* Los 3 alts OUT (iface1) + 1 alt IN (iface2 mic) = 4 alts. */
    check("FreeDSP altCount==4", info.altCount == 4);

    /* Localiza el alt OUT por altSetting. */
    const ToffUsbAltSetting *a1 = NULL, *a2 = NULL, *a3 = NULL, *amic = NULL;
    for (int i = 0; i < info.altCount; i++) {
        const ToffUsbAltSetting *A = &info.alts[i];
        if (A->ifaceNumber == 1 && A->altSetting == 1) a1 = A;
        else if (A->ifaceNumber == 1 && A->altSetting == 2) a2 = A;
        else if (A->ifaceNumber == 1 && A->altSetting == 3) a3 = A;
        else if (A->ifaceNumber == 2) amic = A;
    }
    check("FreeDSP alt1 presente", a1 != NULL);
    check("FreeDSP alt1 subslot=2 bits=16 mp=192",
          a1 && a1->subframeSize == 2 && a1->bitResolution == 16 && a1->epOutMaxPacket == 192);
    check("FreeDSP alt2 subslot=3 bits=24 mp=288",
          a2 && a2->subframeSize == 3 && a2->bitResolution == 24 && a2->epOutMaxPacket == 288);
    check("FreeDSP alt3 subslot=4 bits=32 mp=384",
          a3 && a3->subframeSize == 4 && a3->bitResolution == 32 && a3->epOutMaxPacket == 384);
    check("FreeDSP alt1 epOut=1", a1 && a1->epOutAddress == 1);
    check("FreeDSP mic alt sin epOut (IN)", amic && amic->epOutAddress == 0 && amic->epInFeedbackAddress == 1);
    /* ifaceNumber por alt: el OUT vive en la iface 1, el mic IN en la 2
     * (lo que usa USBDEVFS_SETINTERFACE debe ser el del alt elegido). */
    check("FreeDSP alt1 ifaceNumber==1", a1 && a1->ifaceNumber == 1);
    check("FreeDSP alt3 ifaceNumber==1", a3 && a3->ifaceNumber == 1);
    check("FreeDSP mic ifaceNumber==2", amic && amic->ifaceNumber == 2);
    /* UAC2: sin tabla de tasas (samFreqType=0, count=0) y channels por
     * defecto 2 (FORMAT_TYPE_I no trae bNrChannels). */
    check("FreeDSP alt1 samFreqType==0 count==0", a1 && a1->samFreqType == 0 && a1->discreteRateCount == 0);
    check("FreeDSP alt1 channels==2 (default)", a1 && a1->channels == 2);
    check("FreeDSP mic channels==2 (default)", amic && amic->channels == 2);

    /* pick_alt: 32-bit -> alt3, y 16/24-bit comparten alt2 (contenedor de
     * 24 bits, bit-perfect para ambas profundidades; evita conmutar subslot). */
    ToffUsbAltSetting picked;
    int idx24 = toff_pick_alt(&info, 96000, 2, 24, &picked);
    check("pick_alt 24-bit elige alt2 (subslot=3,bits=24)",
          idx24 >= 0 && picked.altSetting == 2 && picked.subframeSize == 3 && picked.bitResolution == 24);
    int idx32 = toff_pick_alt(&info, 96000, 2, 32, &picked);
    check("pick_alt 32-bit elige alt3 (subslot=4,bits=32)",
          idx32 >= 0 && picked.altSetting == 3 && picked.subframeSize == 4);
    int idx16 = toff_pick_alt(&info, 48000, 2, 16, &picked);
    check("pick_alt 16-bit elige alt2 (contenedor 24-bit bit-perfect)",
          idx16 >= 0 && picked.altSetting == 2 && picked.subframeSize == 3 && picked.bitResolution == 24);
    int idx24Same = toff_pick_alt(&info, 48000, 2, 24, &picked);
    check("pick_alt 16 y 24-bit usan el MISMO altSetting",
          idx16 >= 0 && idx16 == idx24Same && picked.altSetting == 2);
    /* Regla dura: nunca degradar 24->16 si existe alt de 24. */
    toff_pick_alt(&info, 96000, 2, 24, &picked);
    check("pick_alt 24-bit NO degrada a 16-bit", picked.bitResolution >= 24);
}

/* ---- Helpers de blob ---- */
struct BlobBuilder {
    uint8_t b[512];
    int p = 0;
    int wTotalPos = -1;
    void app(std::initializer_list<int> bytes) {
        for (int v : bytes) b[p++] = (uint8_t)v;
    }
    void configHeader(int nIfaces) {
        app({9, 0x02});
        wTotalPos = p;
        app({0, 0}); /* wTotalLength: se parchea con finish() */
        app({3, 1, 0, 0x80, 0xFA}); /* nIfaces, configValue, iConfig, bmAttr, maxPower */
        (void)nIfaces;
    }
    void finish() {
        b[wTotalPos] = (uint8_t)(p & 0xFF);
        b[wTotalPos + 1] = (uint8_t)((p >> 8) & 0xFF);
    }
};

/* ---- Test UAC1 REAL (frmts10.pdf Tabla 2-1 / uapi audio.h):
 * FORMAT_TYPE Type I: d3=bFormatType, d4=bNrChannels, d5=bSubframeSize,
 * d6=bBitResolution, d7=bSamFreqType, tasas de 3B LE desde d8.
 * bLength = 8 + 3*ns (ns>0 discretas; ns==0 -> tLower+tUpper). ---- */
static void test_uac1_format_discrete() {
    BlobBuilder bb;
    bb.configHeader(2);
    bb.app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0}); /* iface0 = AudioControl UAC1 */
    /* iface1 = AudioStreaming OUT: alt0 (sin EP) + alt1 (EP OUT iso). */
    bb.app({9, 0x04, 1, 0, 1, 0x01, 0x02, 0x00, 0}); /* alt0 */
    bb.app({9, 0x04, 1, 1, 1, 0x01, 0x02, 0x00, 0}); /* alt1 */
    bb.app({6, 0x24, 0x01, 1, 0, 0});                /* AS_GENERAL bTerminalLink=1 */
    /* FORMAT_TYPE UAC1 2ch/24-bit, 2 tasas discretas (44100, 48000):
     * bLength = 8 + 3*2 = 14. */
    bb.app({14, 0x24, 0x02, 0x01, 0x02, 0x03, 24, 0x02,
            0x44, 0xAC, 0x00,        /* 44100 LE */
            0x80, 0xBB, 0x00});      /* 48000 LE */
    bb.app({9, 0x05, 0x01, 0x01, 0x80, 0x00, 1, 0, 0}); /* EP OUT 0x01 iso mp=128 bi=1 */
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("UAC1 disc valid", info.valid != 0);
    check("UAC1 disc isUac2==0", info.isUac2 == 0);
    check("UAC1 disc audioControlIface==0", info.audioControlIface == 0);
    check("UAC1 disc asOutIface==1", info.asOutIface == 1);
    check("UAC1 disc altCount==2 (alt0 sin EP + alt1)", info.altCount == 2);

    const ToffUsbAltSetting *a0 = NULL, *a1 = NULL;
    for (int i = 0; i < info.altCount; i++) {
        if (info.alts[i].altSetting == 0) a0 = &info.alts[i];
        else a1 = &info.alts[i];
    }
    check("UAC1 disc alt0 ifaceNumber==1", a0 && a0->ifaceNumber == 1);
    check("UAC1 disc alt1 channels==2 (d4)", a1 && a1->channels == 2);
    check("UAC1 disc alt1 subframeSize==3 (d5)", a1 && a1->subframeSize == 3);
    check("UAC1 disc alt1 bitResolution==24 (d6)", a1 && a1->bitResolution == 24);
    check("UAC1 disc alt1 samFreqType==2 (d7)", a1 && a1->samFreqType == 2);
    check("UAC1 disc alt1 rates 44100/48000 desde d8",
          a1 && a1->discreteRateCount == 2 &&
          a1->discreteRates[0] == 44100 && a1->discreteRates[1] == 48000);
    check("UAC1 disc alt1 epOut=1 mp=128",
          a1 && a1->epOutAddress == 1 && a1->epOutMaxPacket == 128);

    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 48000, 2, 24, &picked);
    check("UAC1 disc pick 48k/24 -> alt1 (nunca alt0 sin EP)",
          idx >= 0 && picked.altSetting == 1 && picked.epOutMaxPacket > 0);
    idx = toff_pick_alt(&info, 44100, 2, 16, &picked);
    check("UAC1 disc pick 44.1k/16 -> alt1", idx >= 0 && picked.altSetting == 1);
    idx = toff_pick_alt(&info, 96000, 2, 24, &picked);
    check("UAC1 disc pick 96k (fuera de discretas) -> -1", idx < 0);
}

/* ---- UAC1 con bSamFreqType==0: rango continuo [tLower, tUpper] ---- */
static void test_uac1_format_continuous() {
    BlobBuilder bb;
    bb.configHeader(2);
    bb.app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0});
    bb.app({9, 0x04, 1, 1, 1, 0x01, 0x02, 0x00, 0});
    bb.app({6, 0x24, 0x01, 1, 0, 0});
    /* 16-bit/subframe 2, continuo 8000..48000: bLength = 14. */
    bb.app({14, 0x24, 0x02, 0x01, 0x02, 0x02, 16, 0x00,
            0x40, 0x1F, 0x00,        /* 8000 LE */
            0x80, 0xBB, 0x00});      /* 48000 LE */
    bb.app({9, 0x05, 0x01, 0x01, 0x80, 0x00, 1, 0, 0});
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("UAC1 cont valid", info.valid != 0);
    const ToffUsbAltSetting *a = info.altCount > 0 ? &info.alts[info.altCount - 1] : NULL;
    check("UAC1 cont samFreqType==0 rango 8000..48000",
          a && a->samFreqType == 0 && a->discreteRateCount == 2 &&
          a->discreteRates[0] == 8000 && a->discreteRates[1] == 48000);
    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 44100, 2, 16, &picked);
    check("UAC1 cont pick 44.1k (dentro de rango) OK", idx >= 0);
    idx = toff_pick_alt(&info, 48000, 2, 16, &picked);
    check("UAC1 cont pick 48k (límite superior) OK", idx >= 0);
    idx = toff_pick_alt(&info, 96000, 2, 16, &picked);
    check("UAC1 cont pick 96k (fuera de rango) -> -1", idx < 0);
}

/* ---- Ejemplo REAL del NXP AN4665 (mono 16-bit, 1 freq 48000, bLength=11) ---- */
static void test_uac1_nxp_mono() {
    BlobBuilder bb;
    bb.configHeader(2);
    bb.app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0});
    bb.app({9, 0x04, 1, 1, 1, 0x01, 0x02, 0x00, 0});
    bb.app({6, 0x24, 0x01, 1, 0, 0});
    /* Bytes exactos de la Table 5-16 (mono, 16-bit, 48 kHz): */
    bb.app({11, 0x24, 0x02, 0x01, 0x01, 0x02, 0x10, 0x01, 0x80, 0xBB, 0x00});
    bb.app({9, 0x05, 0x01, 0x01, 0x80, 0x00, 1, 0, 0});
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("UAC1 nxp valid", info.valid != 0);
    const ToffUsbAltSetting *a = info.altCount > 0 ? &info.alts[info.altCount - 1] : NULL;
    check("UAC1 nxp channels==1 subframe==2 bits==16 freq==48000",
          a && a->channels == 1 && a->subframeSize == 2 &&
          a->bitResolution == 16 && a->samFreqType == 1 &&
          a->discreteRateCount == 1 && a->discreteRates[0] == 48000);
    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 48000, 1, 16, &picked);
    check("UAC1 nxp pick 48k/16 OK", idx >= 0 && picked.bitResolution == 16);
}

/* ---- UAC2 con bitResolution==0 en FORMAT_TYPE_I: fallback subslot*8 ---- */
static void test_uac2_bitres_fallback() {
    BlobBuilder bb;
    bb.configHeader(2);
    bb.app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x20, 0}); /* AC UAC2 */
    bb.app({9, 0x04, 1, 1, 1, 0x01, 0x02, 0x20, 0}); /* AS OUT alt1 */
    bb.app({6, 0x24, 0x01, 1, 0, 0});
    /* FORMAT_TYPE_I con bBitResolution=0 (d5) y bSubslotSize=3 (d4):
     * el fallback debe dejar bitResolution = 3*8 = 24. */
    bb.app({6, 0x24, 0x02, 0x01, 0x03, 0x00});
    bb.app({9, 0x05, 0x01, 0x0D, 0x80, 0x00, 1, 0, 0});
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("UAC2 fallback valid", info.valid != 0);
    check("UAC2 fallback bitResolution==subslot*8==24",
          info.altCount == 1 && info.alts[0].subframeSize == 3 &&
          info.alts[0].bitResolution == 24);
    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 48000, 2, 24, &picked);
    check("UAC2 fallback pick 24-bit OK (no degrada)",
          idx >= 0 && picked.bitResolution == 24 && picked.subframeSize == 3);
}

/* ---- DAC compuesto UAC1: AudioStreaming IN (mic) DESPUÉS de la OUT.
 * El alt del mic trae un FORMAT_TYPE idéntico al de la OUT (trampa): sin
 * endpoint isócrono OUT debe quedar excluido de toff_pick_alt. ---- */
static void test_composite_dac_in_after_out() {
    BlobBuilder bb;
    bb.configHeader(3);
    bb.app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0});   /* iface0 = AC UAC1 */
    /* iface1 = AS OUT: alt0 (sin EP) + alt1 (EP OUT iso 0x01). */
    bb.app({9, 0x04, 1, 0, 1, 0x01, 0x02, 0x00, 0});
    bb.app({9, 0x04, 1, 1, 1, 0x01, 0x02, 0x00, 0});
    bb.app({6, 0x24, 0x01, 1, 0, 0});                  /* AS_GENERAL link=1 */
    bb.app({11, 0x24, 0x02, 0x01, 0x02, 0x02, 16, 0x01, 0x80, 0xBB, 0x00});
    bb.app({9, 0x05, 0x01, 0x01, 0x80, 0x00, 1, 0, 0}); /* EP OUT 0x01 */
    /* iface2 = AS IN (micrófono), DESPUÉS de la OUT: EP IN 0x81, mismo
     * FORMAT_TYPE 16-bit/48000 que la OUT. */
    bb.app({9, 0x04, 2, 1, 1, 0x01, 0x02, 0x00, 0});
    bb.app({6, 0x24, 0x01, 2, 0, 0});                  /* AS_GENERAL link=2 */
    bb.app({11, 0x24, 0x02, 0x01, 0x02, 0x02, 16, 0x01, 0x80, 0xBB, 0x00});
    bb.app({9, 0x05, 0x81, 0x05, 12, 0x00, 1, 0, 0}); /* EP IN 0x81 (mic) */
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("Compuesto valid", info.valid != 0);
    check("Compuesto asOutIface==1 (no 2 del mic)", info.asOutIface == 1);
    check("Compuesto streamingIface==1", info.streamingIface == 1);
    check("Compuesto altCount==3 (alt0 + OUT alt1 + mic alt1)", info.altCount == 3);

    const ToffUsbAltSetting *amic = NULL;
    for (int i = 0; i < info.altCount; i++)
        if (info.alts[i].ifaceNumber == 2) amic = &info.alts[i];
    check("Compuesto mic ifaceNumber==2", amic != NULL);
    check("Compuesto mic sin epOut, epIn=1",
          amic && amic->epOutMaxPacket == 0 && amic->epInFeedbackAddress == 1);

    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 48000, 2, 16, &picked);
    check("Compuesto pick 48k/16 -> alt OUT de iface1",
          idx >= 0 && picked.ifaceNumber == 1 && picked.altSetting == 1 &&
          picked.epOutAddress == 1 && picked.epOutMaxPacket > 0);
    /* Ninguna selección debe caer en el alt del micrófono. */
    int micPicked = 0;
    for (int rate = 8000; rate <= 96000; rate += 8000) {
        for (int bits = 16; bits <= 32; bits += 8) {
            if (toff_pick_alt(&info, rate, 2, bits, &picked) >= 0 &&
                picked.epOutMaxPacket == 0) micPicked = 1;
        }
    }
    check("Compuesto pick nunca elige el alt del mic", !micPicked);
}

/* ---- Alt superior solo si es compatible con la tasa: un DAC con alt1
 * 16-bit/44.1k y alt2 24-bit/48k debe usar alt1 a 44.1k y alt2 a 48k.
 * (Nunca elegir un alt de mayor resolución que no soporta la tasa pedida.) ---- */
static void test_prefer_high_alt_only_if_rate_compatible() {
    BlobBuilder bb;
    bb.configHeader(2);
    bb.app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0});
    /* alt1: UAC1 16-bit, una tasa discreta 44100. */
    bb.app({9, 0x04, 1, 1, 1, 0x01, 0x02, 0x00, 0});
    bb.app({6, 0x24, 0x01, 1, 0, 0});
    bb.app({11, 0x24, 0x02, 0x01, 0x02, 0x02, 16, 0x01, 0x44, 0xAC, 0x00});
    bb.app({9, 0x05, 0x01, 0x01, 0x80, 0x00, 1, 0, 0});
    /* alt2: UAC1 24-bit, una tasa discreta 48000. */
    bb.app({9, 0x04, 1, 2, 1, 0x01, 0x02, 0x00, 0});
    bb.app({6, 0x24, 0x01, 1, 0, 0});
    bb.app({11, 0x24, 0x02, 0x01, 0x02, 0x03, 24, 0x01, 0x80, 0xBB, 0x00});
    bb.app({9, 0x05, 0x01, 0x01, 0x80, 0x01, 1, 0, 0});
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("rate-compat valid", info.valid != 0 && info.altCount == 2);
    ToffUsbAltSetting picked;
    int idx44 = toff_pick_alt(&info, 44100, 2, 16, &picked);
    check("44.1k/16 usa alt1 (alt2 24-bit no soporta 44.1k)",
          idx44 >= 0 && picked.altSetting == 1 && picked.bitResolution == 16);
    int idx48 = toff_pick_alt(&info, 48000, 2, 16, &picked);
    check("48k/16 usa alt2 (contenedor 24-bit compatible)",
          idx48 >= 0 && picked.altSetting == 2 && picked.bitResolution == 24);
    int idx48_24 = toff_pick_alt(&info, 48000, 2, 24, &picked);
    check("48k/24 usa alt2 (mismo alt que 16-bit)",
          idx48_24 >= 0 && idx48_24 == idx48 && picked.altSetting == 2);
}

/* ---- Descriptor de interfaz truncado (bLen<9): d[5..7] no fiables ->
 * no debe crear alts (validación bLen>=9 en case 0x04). ---- */
static void test_short_iface_descriptor_ignored() {
    BlobBuilder bb;
    bb.configHeader(1);
    /* bLength=7 "parece" AudioStreaming (class=1 sub=2) pero está truncado:
     * los bytes de clase/subclase/protocolo no son fiables. */
    bb.app({7, 0x04, 1, 1, 1, 0x01, 0x02});
    bb.app({11, 0x24, 0x02, 0x01, 0x02, 0x02, 16, 0x01, 0x80, 0xBB, 0x00});
    bb.app({9, 0x05, 0x01, 0x01, 0x80, 0x00, 1, 0, 0});
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("Truncado: sin alts (altCount==0)", info.altCount == 0);
    check("Truncado: invalid", info.valid == 0);
}

/* ---- FIIO QX13 (2972:0128): UAC2 con CLOCK_SELECTOR (0x0B).
 * Descriptor real: CLOCK_SOURCE id=41 (0x29), CLOCK_SELECTOR id=40 (0x28,
 * bNrInPins=1, baCSourceID[0]=41) e INPUT_TERMINAL id=2 con bCSourceID=40.
 * toff_parse_uac debe seguir la cadena selector -> source y devolver 41. ---- */
static void test_fiio_qx13_clock_selector() {
    BlobBuilder bb;
    bb.configHeader(2);
    bb.app({9, 0x04, 0, 0, 0, 0x01, 0x01, 0x20, 0}); /* iface 0 AC UAC2 */
    bb.app({9, 0x24, 0x01, 0x00, 0x02, 0x02, 0x00, 0x00, 0x00});
    /* CLOCK_SOURCE 41 (0x29). */
    bb.app({8, 0x24, 0x0A, 41, 0x01, 0x07, 0x00, 0x00});
    /* CLOCK_SELECTOR 40 (0x28): bLength=8, bClockID=40, bNrInPins=1,
     * baCSourceID[0]=41, iClockSelector=0, bmControls=0. */
    bb.app({8, 0x24, 0x0B, 40, 1, 41, 0, 0});
    /* INPUT_TERMINAL 2 (0x02): USB streaming, bCSourceID=40 (selector). */
    bb.app({17, 0x24, 0x02, 2, 0x01, 0x01, 0x00, 40, 2,
            0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00});
    /* AS OUT iface 1 alt 1: AS_GENERAL bTerminalLink=2, FORMAT 24-bit,
     * EP OUT iso async (attr=0x05) + EP IN feedback (fb=1). */
    bb.app({9, 0x04, 1, 1, 0, 0x01, 0x02, 0x20, 0});
    bb.app({7, 0x24, 0x01, 2, 0x00, 0x00, 0x00});
    bb.app({6, 0x24, 0x02, 0x01, 0x03, 24});
    bb.app({7, 0x05, 0x01, 0x05, 0x20, 0x01, 1});
    bb.app({7, 0x05, 0x81, 0x11, 0x04, 0x00, 1});
    bb.finish();

    ToffUsbAudioInfo info;
    toff_parse_uac(bb.b, bb.p, &info);
    check("QX13 valid", info.valid != 0);
    check("QX13 isUac2==1", info.isUac2 == 1);
    check("QX13 asTerminalLink==2", info.asTerminalLink == 2);
    check("QX13 clockSourceId==41 (selector 40 -> source 41)",
          info.clockSourceId == 41);
    check("QX13 altCount==1", info.altCount == 1);
    check("QX13 EP OUT async attr=0x05",
          info.altCount == 1 && info.alts[0].epOutAttr == 0x05 &&
          info.alts[0].epOutMaxPacket == 288);
    check("QX13 EP feedback IN detectado (fb=1)",
          info.altCount == 1 && info.alts[0].epInFeedbackAddress == 1);
    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 96000, 2, 24, &picked);
    check("QX13 pick 96k/24 OK", idx >= 0 && picked.bitResolution == 24);
}

int main() {
    test_packing_s24_3le();
    test_packing_s32_le();
    test_packing_s16_le();
    test_pack_frames();
    test_accumulator();
    test_freedsp_uac2();
    test_uac1_format_discrete();
    test_uac1_format_continuous();
    test_uac1_nxp_mono();
    test_uac2_bitres_fallback();
    test_composite_dac_in_after_out();
    test_prefer_high_alt_only_if_rate_compatible();
    test_short_iface_descriptor_ignored();
    test_fiio_qx13_clock_selector();
    if (g_fails == 0) printf("\nTODOS LOS TESTS PUROS OK\n");
    else printf("\n%d FALLOS\n", g_fails);
    return g_fails == 0 ? 0 : 1;
}