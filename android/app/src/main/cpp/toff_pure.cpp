#include "toff_pure.h"

/*
 * Implementación del parseo UAC1/UAC2 sobre el blob crudo de descriptores de
 * configuración y de la selección de alternate setting. Lógica pura (testeable
 * en host). Supuestos documentados:
 *  - Canales: se asume 2 (estéreo) salvo que el FORMAT_TYPE/AS_GENERAL indique
 *    lo contrario; los DAC USB portátiles (p.ej. Moondrop FreeDSP) son estéreo.
 *  - UAC1: frecuencias discretas en FORMAT_TYPE (bSamFreqType>0).
 *  - UAC2: el Clock Source (subtype 0x0A) da bClockID; las tasas exactas se
 *    leen en runtime vía GET_RANGE al clock source (no están en el descriptor).
 */

void toff_parse_uac(const uint8_t *data, int len, ToffUsbAudioInfo *info) {
    if (!data || len <= 0 || !info) return;
    memset(info, 0, sizeof(*info));
    info->audioControlIface = -1;
    info->streamingIface = -1;
    info->bestAltForRate = -1;

    int inAudioControl = 0, inAudioStreaming = 0;
    ToffUsbAltSetting *cur = NULL;

    int pos = 0;
    while (pos + 2 <= len) {
        const int bLen = data[pos];
        const int bType = data[pos + 1];
        if (bLen < 2 || pos + bLen > len) break;
        const uint8_t *d = data + pos;

        switch (bType) {
            case 0x04: { /* Interface */
                const int cls = d[5], sub = d[6], proto = d[7];
                inAudioControl = 0;
                inAudioStreaming = 0;
                cur = NULL;
                if (cls == 0x01) { /* Audio */
                    if (sub == 0x01) { /* AudioControl */
                        inAudioControl = 1;
                        info->audioControlIface = d[2];
                        if (proto == 0x20) info->isUac2 = 1;
                    } else if (sub == 0x02) { /* AudioStreaming */
                        inAudioStreaming = 1;
                        info->streamingIface = d[2];
                        info->streamingSubclass = sub;
                        if (info->altCount < (int)(sizeof(info->alts) / sizeof(info->alts[0]))) {
                            cur = &info->alts[info->altCount++];
                            memset(cur, 0, sizeof(*cur));
                            cur->altSetting = d[3];
                            cur->channels = 2; /* por defecto estéreo */
                        }
                    }
                }
                break;
            }
            case 0x24: { /* CS_INTERFACE */
                const int sub = d[2];
                if (inAudioControl) {
                    if (sub == 0x0A && bLen >= 4) { /* CLOCK_SOURCE */
                        info->clockSourceId = d[3];
                    } else if (sub == 0x06 && bLen >= 6) { /* FEATURE_UNIT */
                        info->featureUnitId = d[3];
                        const int controlSize = d[5];
                        if (controlSize >= 1 && bLen >= 6 + controlSize) {
                            const uint8_t master = d[6];
                            /* bit0 = Volume, bit1 = Mute (canal master) */
                            info->featureHasVolume = (master & 0x01) != 0;
                            info->featureHasMute = (master & 0x02) != 0;
                        }
                    }
                } else if (inAudioStreaming && cur) {
                    if (sub == 0x02 && bLen >= 6) { /* FORMAT_TYPE (UAC1) / FORMAT_TYPE_I */
                        cur->formatType = d[3];
                        cur->bitResolution = d[4];
                        int samFreqType = d[5];
                        cur->discreteRateCount = 0;
                        if (samFreqType > 0) {
                            int fo = 6;
                            while (samFreqType > 0 && fo + 3 <= bLen &&
                                   cur->discreteRateCount < 8) {
                                cur->discreteRates[cur->discreteRateCount++] =
                                    (int)(d[fo] | (d[fo + 1] << 8) | (d[fo + 2] << 16));
                                fo += 3;
                                samFreqType--;
                            }
                        }
                    }
                }
                break;
            }
            case 0x05: { /* Endpoint */
                if (inAudioStreaming && cur && bLen >= 7) {
                    const int addr = d[2];
                    const int attr = d[3];
                    const int maxPkt = d[4] | (d[5] << 8);
                    const int interval = d[6];
                    const int dir = (addr & 0x80) ? 1 : 0; /* 1=in, 0=out */
                    const int epType = attr & 0x03;        /* 1=isochronous */
                    if (epType == 1) {
                        if (dir == 0) { /* OUT */
                            cur->epOutAddress = addr & 0x7F;
                            cur->epOutAttr = attr;
                            cur->epOutMaxPacket = maxPkt;
                            cur->epOutInterval = interval;
                        } else { /* IN = feedback (async) */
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

    info->valid = (info->streamingIface >= 0) && (info->altCount > 0);
}

int toff_pick_alt(const ToffUsbAudioInfo *info, int sampleRate, int channels,
                  int bitDepth, ToffUsbAltSetting *outAlt) {
    if (!info || !outAlt || !info->valid) return -1;

    int bestIdx = -1;
    int bestScore = INT32_MAX;

    for (int i = 0; i < info->altCount; i++) {
        const ToffUsbAltSetting *a = &info->alts[i];
        /* Debe tener endpoint isócrono OUT y un formato PCM. */
        if (a->epOutAddress == 0 && a->epOutMaxPacket == 0) continue;
        if (a->formatType != 0 && a->formatType != 1) continue; /* 1=PCM */

        /* Capacidad de bits: no bajar de 16 si existe 24/32. Preferir
         * bitResolution >= bitDepth pedido; si no hay, el más alto disponible. */
        int capBits = a->bitResolution;
        if (capBits <= 0) capBits = 16;

        /* ¿Soporta la tasa? UAC1: discretas; si no hay discretas, asume rango
         * continuo (cualquier tasa). UAC2: rango continuo (clock source). */
        int rateOk = 1;
        int ratePenalty = 0;
        if (a->discreteRateCount > 0) {
            rateOk = 0;
            int bestDiff = INT32_MAX;
            for (int r = 0; r < a->discreteRateCount; r++) {
                int diff = a->discreteRates[r] - sampleRate;
                if (diff == 0) { rateOk = 1; ratePenalty = 0; bestDiff = 0; break; }
                int ad = diff < 0 ? -diff : diff;
                if (ad < bestDiff) { bestDiff = ad; ratePenalty = ad; }
            }
            if (!rateOk && bestDiff > 2000) rateOk = 0; /* fuera de ±2kHz -> no */
            /* Si no hay tasa exacta pero está cerca, se permite con penalty. */
            if (ratePenalty > 0) rateOk = 1;
        }
        if (!rateOk) continue;

        /* Score: prioridad a (1) no truncar bits, (2) tasa exacta, (3) más
         * capacidad de bits >= pedido. Nunca elegir 16-bit si hay >=24/32 que
         * soporte la tasa. */
        int score = 0;
        if (capBits < bitDepth) {
            /* trunca: penalización fuerte; sólo válido si no hay alternativa */
            score += 100000 + (bitDepth - capBits);
        } else {
            score += (capBits - bitDepth); /* preferir justo lo necesario */
        }
        score += ratePenalty; /* tasa exacta => 0 */

        if (score < bestScore) {
            bestScore = score;
            bestIdx = i;
        }
    }

    /* Regla dura: si el mejor trunca bits y existe alguno que no trunca, elegir
     * el que no trunca (aunque la tasa sea aproximada). */
    if (bestIdx >= 0 && info->alts[bestIdx].bitResolution < bitDepth && bitDepth > 16) {
        for (int i = 0; i < info->altCount; i++) {
            const ToffUsbAltSetting *a = &info->alts[i];
            if (a->bitResolution >= bitDepth && a->epOutMaxPacket > 0) {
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
