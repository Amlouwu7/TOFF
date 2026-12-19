// Test unitario local (host) de la lógica pura: empaquetado PCM, acumulador
// fraccional y parseo/selección UAC. Se compila con clang sin Android/JNI.
#include "toff_pure.h"
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

static int g_fails = 0;
static void check(const char *name, int cond) {
    if (cond) printf("OK   %s\n", name);
    else { g_fails++; printf("FAIL %s\n", name); }
}

static void test_packing_s24_3le() {
    // 24-bit 0x123456 left-aligned en int32 (dr_flac: v<<8) = 0x12345600
    int32_t s = (int32_t)0x12345600;
    uint8_t out[3];
    toff_pack_sample(s, TOFF_FMT_S24_3LE, out);
    // s>>8 = 0x123456 -> LE bytes [0x56,0x34,0x12]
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
    // 16-bit left-aligned (dr_flac: v<<16). 0x1234 -> 0x12340000
    int32_t s = (int32_t)0x12340000;
    uint8_t out[2];
    toff_pack_sample(s, TOFF_FMT_S16_LE, out);
    // s>>16 = 0x1234 -> LE [0x34,0x12]
    check("S16_LE byte0=0x34", out[0] == 0x34);
    check("S16_LE byte1=0x12", out[1] == 0x12);
}

static void test_pack_frames() {
    int32_t frames[4] = { (int32_t)0x00000100, (int32_t)0x0000FF00, (int32_t)0x7FFF0000, (int32_t)0x80000000 };
    uint8_t dst[16];
    // 2 frames stereo S24_3LE = 2*2*3 = 12 bytes
    int n = toff_pack_frames(frames, 2, 2, TOFF_FMT_S24_3LE, dst, sizeof(dst));
    check("pack_frames 2f/2ch S24 = 12 bytes", n == 12);
    int n2 = toff_pack_frames(frames, 2, 2, TOFF_FMT_S32_LE, dst, 4); // cap insuficiente
    check("pack_frames cap insuficiente = -1", n2 == -1);
}

static void test_accumulator() {
    // 44.1 kHz a ticks de 1 ms => 44.1 frames/tick. En 1000 ticks => 44100.
    ToffFrameAccumulator a; toff_acc_init(&a);
    long total = 0;
    for (int i = 0; i < 1000; i++) total += toff_acc_take(&a, 44.1);
    check("accumulator 44.1kHz*1000ms = 44100", total == 44100);

    // 96 kHz: 96 frames/ms exacto => 96000 en 1000 ticks
    toff_acc_init(&a);
    total = 0;
    for (int i = 0; i < 1000; i++) total += toff_acc_take(&a, 96.0);
    check("accumulator 96kHz*1000ms = 96000", total == 96000);

    // 192 kHz
    toff_acc_init(&a);
    total = 0;
    for (int i = 0; i < 500; i++) total += toff_acc_take(&a, 192.0);
    check("accumulator 192kHz*500ms = 96000", total == 96000);
}

// Construye un blob de descriptores: AudioStreaming(alt1,OUT) + FORMAT_TYPE
// (24-bit, discrete 96000) + endpoint iso OUT.
static int build_blob(uint8_t *buf) {
    int p = 0;
    // Interface descriptor (9 bytes): AudioStreaming, alt=1, 1 EP
    buf[p++] = 9; buf[p++] = 0x04; buf[p++] = 1; /* iface num */
    buf[p++] = 1; /* altSetting */ buf[p++] = 1; /* numEP */
    buf[p++] = 0x01; /* class Audio */ buf[p++] = 0x02; /* subclass AudioStreaming */
    buf[p++] = 0x00; /* protocol UAC1 */ buf[p++] = 0; /* iInterface */
    // FORMAT_TYPE (UAC1): bLength=9, 0x24, sub=0x02, fmt=1(PCM), bitRes=24, samFreqType=1, 96000 LE
    buf[p++] = 9; buf[p++] = 0x24; buf[p++] = 0x02;
    buf[p++] = 1;   /* bFormatType PCM */
    buf[p++] = 24;  /* bBitResolution */
    buf[p++] = 1;   /* bSamFreqType = 1 discrete */
    buf[p++] = 0x00; buf[p++] = 0x77; buf[p++] = 0x01; /* 96000 = 0x017700 LE */
    // Endpoint descriptor (9 bytes): iso OUT async
    buf[p++] = 9; buf[p++] = 0x05;
    buf[p++] = 0x01;   /* bEndpointAddress = EP1 OUT */
    buf[p++] = 0x01;   /* bmAttributes: iso(01), async */
    buf[p++] = 0x80; buf[p++] = 0x00; /* wMaxPacketSize = 128 */
    buf[p++] = 1;      /* bInterval = 1 (microframe) */
    buf[p++] = 0; buf[p++] = 0; /* bRefresh, bSynchAddress */
    return p;
}

static void test_parse_and_pick() {
    uint8_t blob[256];
    int len = build_blob(blob);
    ToffUsbAudioInfo info;
    toff_parse_uac(blob, len, &info);
    check("parse valid", info.valid != 0);
    check("parse streaming iface", info.streamingIface == 1);
    check("parse altCount=1", info.altCount == 1);
    check("parse bitResolution=24", info.alts[0].bitResolution == 24);
    check("parse discrete rate 96000",
          info.alts[0].discreteRateCount == 1 && info.alts[0].discreteRates[0] == 96000);
    check("parse ep OUT addr=1", info.alts[0].epOutAddress == 1);
    check("parse ep maxPacket=128", info.alts[0].epOutMaxPacket == 128);

    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 96000, 2, 24, &picked);
    check("pick_alt found for 96k/24", idx == 0);
    check("pick_alt bitResolution 24", picked.bitResolution == 24);
}

static void test_pick_no_truncate() {
    //_blob con dos alts: alt1=16-bit@44100, alt2=24-bit@44100. Pedir 24 -> elegir 24.
    uint8_t b[512]; int p = 0;
    auto addIf = [&](int alt, int bitRes, int rate) {
        b[p++]=9;b[p++]=0x04;b[p++]=1;b[p++]=(uint8_t)alt;b[p++]=1;
        b[p++]=0x01;b[p++]=0x02;b[p++]=0x00;b[p++]=0;
        b[p++]=9;b[p++]=0x24;b[p++]=0x02;b[p++]=1;b[p++]=(uint8_t)bitRes;b[p++]=1;
        b[p++]=(uint8_t)(rate&0xFF);b[p++]=(uint8_t)((rate>>8)&0xFF);b[p++]=(uint8_t)((rate>>16)&0xFF);
        b[p++]=9;b[p++]=0x05;b[p++]=0x01;b[p++]=0x01;
        b[p++]=0x80;b[p++]=0x00;b[p++]=1;b[p++]=0;b[p++]=0;
    };
    addIf(1, 16, 44100);
    addIf(2, 24, 44100);
    ToffUsbAudioInfo info; toff_parse_uac(b, p, &info);
    check("two alts parsed", info.altCount == 2);
    ToffUsbAltSetting picked;
    int idx = toff_pick_alt(&info, 44100, 2, 24, &picked);
    check("pick 24-bit over 16-bit", idx == 1 && picked.bitResolution == 24);
}

int main() {
    test_packing_s24_3le();
    test_packing_s32_le();
    test_packing_s16_le();
    test_pack_frames();
    test_accumulator();
    test_parse_and_pick();
    test_pick_no_truncate();
    if (g_fails == 0) printf("\nTODOS LOS TESTS PURos OK\n");
    else printf("\n%d FALLOS\n", g_fails);
    return g_fails == 0 ? 0 : 1;
}
