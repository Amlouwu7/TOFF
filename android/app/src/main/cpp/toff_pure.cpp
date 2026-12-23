#include "toff_pure.h"

/*
 * Parseo UAC1/UAC2 sobre el blob crudo de descriptores de configuración y
 * selección de alternate setting. Lógica pura (testeable en host).
 *
 * Subtypes CS_INTERFACE (AC): HEADER=0x01, INPUT_TERMINAL=0x02,
 * OUTPUT_TERMINAL=0x03, MIXER=0x04, SELECTOR=0x05, FEATURE_UNIT=0x06,
 * CLOCK_SOURCE=0x0A, CLOCK_SELECTOR=0x0B.  (AS): AS_GENERAL=0x01, FORMAT_TYPE=0x02.
 *
 * Layouts UAC2 (offsets dentro del descriptor CS_INTERFACE 0x24):
 *  FORMAT_TYPE_I (6B):   d3=bFormatType, d4=bSubslotSize, d5=bBitResolution.
 *  INPUT_TERMINAL (17B): d3=bTerminalID, d4-5=wTerminalType, d6=bAssoc,
 *                        d7=bCSourceID, d8=bNrChannels.
 *  OUTPUT_TERMINAL (12B):d3=bTerminalID, d4-5=wTerminalType, d6=bAssoc,
 *                        d7=bSourceID, d8=bCSourceID.
 *  FEATURE_UNIT:         d3=bUnitID, d4=bSourceID.
 *  CLOCK_SOURCE (8B):    d3=bClockID.
 *  CLOCK_SELECTOR (8B):  d3=bClockID, d4=bNrInPins, d5=baCSourceID[0].
 *  AS_GENERAL:           d3=bTerminalLink.
 *
 * Layout UAC1 FORMAT_TYPE (frmts10.pdf Tabla 2-1; bLength = 8 + 3*ns):
 *  d3=bFormatType, d4=bNrChannels, d5=bSubframeSize, d6=bBitResolution,
 *  d7=bSamFreqType (0=continuo -> d8..d13 = tLower+tUpper; n>0 = n tasas de
 *  3 bytes LE desde d8).
 *
 * CLAVE (FreeDSP 35d8:1496 tiene ruta de SALIDA y de MICRÓFONO): el
 * clockSourceId y el featureUnitId se resuelven SIGUIENDO LA RUTA DE SALIDA
 * desde el bTerminalLink del AS OUT: IT(bTerminalLink).bCSourceID = clock;
 * si apunta a un CLOCK_SELECTOR (0x0B) se sigue su baCSourceID[0] hasta un
 * CLOCK_SOURCE (0x0A). FU con bSourceID == bTerminalLink = feature unit.
 * NO se toma "el último CS/FU" (sería el del micrófono: CS10/FU5).
 */

#define TOFF_MAX_ENTITIES 24
#define TOFF_MAX_AS_IFACES 4

namespace {
struct AcEnt {
    int sub;       /* CS_INTERFACE subtype */
    int id;        /* bTerminalID / bUnitID / bClockID */
    int sourceId;  /* bSourceID (OT, FU) */
    int cSourceId; /* bCSourceID (IT, OT) / baCSourceID[0] (CLOCK_SELECTOR) */
    int wTermType; /* wTerminalType (IT, OT) */
};

/* Si `clockId` identifica un CLOCK_SELECTOR (0x0B), sigue su primer
 * baCSourceID en cadena hasta llegar a un CLOCK_SOURCE (0x0A). Tope de 4
 * saltos para no quedarse en un ciclo si el descriptor está corrupto. */
static int resolve_clock_chain(const AcEnt *ents, int nEnts, int clockId) {
    int cur = clockId;
    for (int hop = 0; hop < 4; hop++) {
        int next = 0;
        for (int i = 0; i < nEnts; i++) {
            if (ents[i].id == cur && ents[i].sub == 0x0B) {
                next = ents[i].cSourceId;
                break;
            }
        }
        if (next == 0 || next == cur) break;
        cur = next;
    }
    return cur;
}
} /* namespace */

void toff_parse_uac(const uint8_t *data, int len, ToffUsbAudioInfo *info) {
    if (!data || len <= 0 || !info) return;
    memset(info, 0, sizeof(*info));
    info->audioControlIface = -1;
    info->streamingIface = -1;
    info->asOutIface = -1;
    info->asTerminalLink = -1;
    info->featureMuteChannel = -1;
    info->bestAltForRate = -1;

    AcEnt ents[TOFF_MAX_ENTITIES];
    int nEnts = 0;
    int asTermLink[TOFF_MAX_AS_IFACES];
    for (int i = 0; i < TOFF_MAX_AS_IFACES; i++) asTermLink[i] = -1;

    int inAC = 0, inAS = 0;
    int curAsIface = -1;
    ToffUsbAltSetting *cur = NULL;

    int pos = 0;
    while (pos + 2 <= len) {
        const int bLen = data[pos];
        const int bType = data[pos + 1];
        if (bLen < 2 || pos + bLen > len) break;
        const uint8_t *d = data + pos;

        switch (bType) {
            case 0x04: { /* Interface */
                /* El descriptor de interfaz estándar mide 9 bytes: sin esa
                 * longitud, d[5..7] (clase/subclase/protocolo) no son fiables
                 * (descriptor truncado de otro tipo) y no se debe parsear. */
                if (bLen < 9) break;
                const int cls = d[5], sub = d[6], proto = d[7];
                const int ifaceNum = d[2];
                inAC = 0; inAS = 0; cur = NULL;
                if (cls == 0x01) { /* Audio */
                    if (sub == 0x01) { /* AudioControl */
                        inAC = 1;
                        info->audioControlIface = ifaceNum;
                        if (proto == 0x20) info->isUac2 = 1;
                    } else if (sub == 0x02) { /* AudioStreaming */
                        inAS = 1;
                        info->streamingSubclass = sub;
                        if (ifaceNum != curAsIface) curAsIface = ifaceNum;
                        if (info->altCount < (int)(sizeof(info->alts) / sizeof(info->alts[0]))) {
                            cur = &info->alts[info->altCount++];
                            memset(cur, 0, sizeof(*cur));
                            cur->ifaceNumber = ifaceNum;
                            cur->altSetting = d[3];
                            cur->channels = 2; /* por defecto estéreo */
                        }
                    }
                }
                break;
            }
            case 0x24: { /* CS_INTERFACE */
                const int sub = d[2];
                if (inAC) {
                    if (nEnts < TOFF_MAX_ENTITIES) {
                        AcEnt *E = &ents[nEnts++];
                        E->sub = sub;
                        E->id = (bLen > 3) ? d[3] : 0;
                        E->sourceId = 0; E->cSourceId = 0; E->wTermType = 0;
                        if (sub == 0x02 && bLen >= 8) { /* INPUT_TERMINAL */
                            E->wTermType = d[4] | (d[5] << 8);
                            E->cSourceId = d[7]; /* UAC2: bCSourceID */
                        } else if (sub == 0x03 && bLen >= 8) { /* OUTPUT_TERMINAL */
                            E->wTermType = d[4] | (d[5] << 8);
                            E->sourceId = d[7];
                            if (bLen >= 9) E->cSourceId = d[8];
                        } else if (sub == 0x06 && bLen >= 5) { /* FEATURE_UNIT */
                            E->sourceId = d[4];
                        } else if (sub == 0x0B && bLen >= 6) { /* CLOCK_SELECTOR */
                            E->id = d[3];
                            E->cSourceId = d[5]; /* primer baCSourceID */
                        }
                        /* CLOCK_SOURCE (0x0A): id ya capturado en E->id=d[3] */
                    }
                } else if (inAS && cur) {
                    if (sub == 0x01 && bLen >= 4) { /* AS_GENERAL */
                        if (curAsIface >= 0 && curAsIface < TOFF_MAX_AS_IFACES &&
                            asTermLink[curAsIface] < 0) {
                            asTermLink[curAsIface] = d[3]; /* bTerminalLink */
                        }
                    } else if (sub == 0x02) { /* FORMAT_TYPE(_I) */
                        if (info->isUac2) {
                            /* UAC2 FORMAT_TYPE_I (6B): d3=bFormatType,
                             * d4=bSubslotSize, d5=bBitResolution. NO hay tabla
                             * de frecuencias (el rango vive en el Clock Source). */
                            if (bLen >= 6) {
                                cur->formatType = d[3];
                                cur->subframeSize = d[4];
                                cur->bitResolution = d[5];
                                cur->samFreqType = 0;
                                cur->discreteRateCount = 0;
                            }
                        } else if (bLen >= 8) {
                            /* UAC1 FORMAT_TYPE (bLength = 8 + 3*ns):
                             * d3=bFormatType, d4=bNrChannels, d5=bSubframeSize,
                             * d6=bBitResolution, d7=bSamFreqType y, desde d8,
                             * ns frecuencias de 3 bytes LE. bSamFreqType==0 =>
                             * continuo: d8..d13 = tLowerSamFreq + tUpperSamFreq
                             * (se guardan como discreteRates[0..1] = rango). */
                            cur->formatType = d[3];
                            cur->channels = d[4];
                            cur->subframeSize = d[5];
                            cur->bitResolution = d[6];
                            cur->samFreqType = d[7];
                            cur->discreteRateCount = 0;
                            int fo = 8;
                            while (fo + 3 <= bLen && cur->discreteRateCount < 8) {
                                cur->discreteRates[cur->discreteRateCount++] =
                                    (int)(d[fo] | (d[fo + 1] << 8) | (d[fo + 2] << 16));
                                fo += 3;
                            }
                        }
                        /* Fallback: si el descriptor no trae bitResolution
                         * (0), el ancho real lo dicta el subframe: subframe*8
                         * bits. (pick_alt todavía cae a 16 si eso falla.) */
                        if (cur->bitResolution == 0 && cur->subframeSize > 0)
                            cur->bitResolution = cur->subframeSize * 8;
                    }
                }
                break;
            }
            case 0x05: { /* Endpoint */
                if (inAS && cur && bLen >= 7) {
                    const int addr = d[2];
                    const int attr = d[3];
                    const int maxPkt = d[4] | (d[5] << 8);
                    const int interval = d[6];
                    const int dir = (addr & 0x80) ? 1 : 0; /* 1=in, 0=out */
                    const int epType = attr & 0x03;        /* 1=isócrono */
                    if (epType == 1) {
                        if (dir == 0) { /* OUT */
                            cur->epOutAddress = addr & 0x7F;
                            cur->epOutAttr = attr;
                            cur->epOutMaxPacket = maxPkt;
                            cur->epOutInterval = interval;
                        } else { /* IN = feedback (async) o micrófono */
                            cur->epInFeedbackAddress = addr & 0x7F;
                        }
                    }
                }
                break;
            }
            default:
                break;
        }
        pos += bLen;
    }

    /* ---- Fase 2: resolución de la ruta de SALIDA ---- */

    /* asOutIface: la interfaz AudioStreaming que tiene un alt con EP iso OUT.
     * (El AS IN del micrófono sólo tiene EP IN, así que se descarta.) */
    for (int i = 0; i < info->altCount; i++) {
        if (info->alts[i].epOutMaxPacket > 0 || info->alts[i].epOutAddress != 0) {
            info->asOutIface = info->alts[i].ifaceNumber;
            break;
        }
    }
    info->streamingIface = info->asOutIface; /* el motor usa streamingIface */
    if (info->asOutIface >= 0 && info->asOutIface < TOFF_MAX_AS_IFACES)
        info->asTerminalLink = asTermLink[info->asOutIface];

    const int tl = info->asTerminalLink;

    /* clockSourceId: IT(asTerminalLink).bCSourceID (UAC2). Fallbacks: OT con
     * terminal físico (no USB streaming) y, en último caso, el primer CS. */
    if (tl >= 0) {
        for (int i = 0; i < nEnts; i++) {
            if (ents[i].sub == 0x02 && ents[i].id == tl && ents[i].cSourceId != 0) {
                info->clockSourceId = resolve_clock_chain(ents, nEnts, ents[i].cSourceId);
                break;
            }
        }
    }
    if (info->clockSourceId == 0) {
        for (int i = 0; i < nEnts; i++) {
            if (ents[i].sub == 0x03 && ents[i].cSourceId != 0 &&
                (ents[i].wTermType & 0xFFF0) != 0x0100) { /* no USB streaming */
                info->clockSourceId = resolve_clock_chain(ents, nEnts, ents[i].cSourceId);
                break;
            }
        }
    }
    if (info->clockSourceId == 0) {
        for (int i = 0; i < nEnts; i++)
            if (ents[i].sub == 0x0A) { info->clockSourceId = ents[i].id; break; }
    }

    /* featureUnitId: FU con bSourceID == asTerminalLink (alimentado directa-
     * mente por el IT de la ruta de salida). Fallback: cadena vía OT. */
    if (tl >= 0) {
        for (int i = 0; i < nEnts; i++) {
            if (ents[i].sub == 0x06 && ents[i].sourceId == tl) {
                info->featureUnitId = ents[i].id;
                break;
            }
        }
    }
    if (info->featureUnitId == 0) {
        for (int i = 0; i < nEnts && info->featureUnitId == 0; i++) {
            if (ents[i].sub == 0x03 && ents[i].sourceId != 0) {
                int src = ents[i].sourceId;
                for (int j = 0; j < nEnts; j++) {
                    if (ents[j].sub == 0x06 && ents[j].id == src) {
                        info->featureUnitId = ents[j].id;
                        break;
                    }
                }
            }
        }
    }

    info->valid = (info->streamingIface >= 0) && (info->altCount > 0);
}

/* Compatibilidad de tasa de un alternate setting: devuelve la penalización
 * (0 = exacta, >0 = tolerancia ±2000 Hz) o -1 si no soporta sampleRate. */
static int alt_rate_penalty(const ToffUsbAudioInfo *info,
                            const ToffUsbAltSetting *a, int sampleRate) {
    /* UAC1 continuo (samFreqType==0 con discreteRates[0..1]=rango):
     * OK si sampleRate cae dentro; fuera, tolera ±2000 Hz como cerca.
     * UAC1 con tasas discretas: exacta o la más cercana (±2000 Hz).
     * UAC2 (sin tabla): rango continuo vía Clock Source, siempre OK. */
    if (!info->isUac2 && a->samFreqType == 0 && a->discreteRateCount == 2) {
        int lo = a->discreteRates[0] < a->discreteRates[1]
            ? a->discreteRates[0] : a->discreteRates[1];
        int hi = a->discreteRates[0] < a->discreteRates[1]
            ? a->discreteRates[1] : a->discreteRates[0];
        if (sampleRate >= lo && sampleRate <= hi) return 0;
        int diff = sampleRate < lo ? lo - sampleRate : sampleRate - hi;
        return diff <= 2000 ? diff : -1;
    }
    if (a->discreteRateCount > 0) {
        int bestDiff = INT32_MAX;
        for (int r = 0; r < a->discreteRateCount; r++) {
            int diff = a->discreteRates[r] - sampleRate;
            if (diff == 0) return 0;
            int ad = diff < 0 ? -diff : diff;
            if (ad < bestDiff) bestDiff = ad;
        }
        /* Tolerancia: la discreta más cercana debe estar a <=2000 Hz. */
        return bestDiff <= 2000 ? bestDiff : -1;
    }
    return 0;
}

int toff_pick_alt(const ToffUsbAudioInfo *info, int sampleRate, int channels,
                  int bitDepth, ToffUsbAltSetting *outAlt) {
    if (!info || !outAlt || !info->valid) return -1;

    int bestIdx = -1;
    int bestScore = INT32_MAX;

    /*
     * Contenedor preferido: para PCM de 16 y 24 bits se busca un alt de 24
     * bits (o 32 si no hay 24) compatible con la tasa, en lugar de alternar
     * entre subslot=2 (S16_LE) y subslot=3 (S24_3LE) en cada pista.
     *
     * dr_flac entrega las muestras int32 ALINEADAS A LA IZQUIERDA:
     *   16-bit -> v << 16, 24-bit -> v << 8.
     * Empaquetar 16-bit en un alt de 24/32 bits rellena los LSB con ceros
     * (S24_3LE: v<<8; S32_LE: v<<16), por lo que es 100% lossless/bit-perfect
     * y mantiene UN único alternate setting físico para pistas 16 y 24-bit:
     * evita la conmutación subslot=2 <-> subslot=4 en el DAC y su click.
     *
     * Regla: si existe un alt >=24 bits compatible con la tasa, se prefiere
     * el menor de ellos (24 antes que 32) para ambas profundidades <=24; solo
     * se usa un alt de 16-bit si no hay ninguno superior compatible. Para
     * 32-bit la exigencia es >=32 bits (sin truncar).
     */
    const int minWantBits = (bitDepth > 0 && bitDepth <= 24) ? 24 : bitDepth;

    for (int i = 0; i < info->altCount; i++) {
        const ToffUsbAltSetting *a = &info->alts[i];
        /* Debe tener endpoint isócrono OUT (epOutMaxPacket>0 sólo se rellena
         * al parsear un EP iso OUT; descarta alts de micrófono/alt0 sin EP)
         * y un formato PCM. */
        if (a->epOutMaxPacket <= 0 || a->epOutAddress == 0) continue;
        if (a->formatType != 0 && a->formatType != 1) continue; /* 1=PCM */

        /* Capacidad de bits: no bajar de 24 si existe 24/32. */
        int capBits = a->bitResolution;
        if (capBits <= 0) capBits = 16;

        int ratePenalty = alt_rate_penalty(info, a, sampleRate);
        if (ratePenalty < 0) continue;

        /* Score: (1) no truncar bajo minWantBits, (2) tasa exacta,
         * (3) contenedor justo (24 antes que 32). */
        int score = 0;
        if (capBits < minWantBits) {
            score += 100000 + (minWantBits - capBits); /* penalización fuerte */
        } else {
            score += (capBits - minWantBits); /* preferir justo lo necesario */
        }
        score += ratePenalty;

        if (score < bestScore) {
            bestScore = score;
            bestIdx = i;
        }
    }

    /* Regla dura: si el mejor trunca bits (p.ej. 24-bit en alt de 16) y
     * existe otro compatible con la tasa que no trunca, elegir ese. */
    if (bestIdx >= 0 && info->alts[bestIdx].bitResolution < bitDepth && bitDepth > 16) {
        for (int i = 0; i < info->altCount; i++) {
            const ToffUsbAltSetting *a = &info->alts[i];
            if (a->bitResolution >= bitDepth && a->epOutMaxPacket > 0 &&
                a->epOutAddress != 0 &&
                alt_rate_penalty(info, a, sampleRate) >= 0) {
                bestIdx = i;
                break;
            }
        }
    }

    if (bestIdx < 0) return -1;
    if (outAlt) *outAlt = info->alts[bestIdx];
    (void)channels; /* selección por tasa+bits; canales del DAC fijos */
    return bestIdx;
}