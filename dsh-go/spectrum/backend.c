#include "phonehw_plugin.h"

#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define FFT_SIZE 1024U
#define FFT_BINS (FFT_SIZE / 2U + 1U)
#define SPECTRUM_BARS 48U
#define PI 3.14159265358979323846264338327950288
#define QUIET_AMPLITUDE 1.0e-5
#define DB_FLOOR (-120.0)

static int display_gain_db;

static int append_format(char *output, unsigned capacity, unsigned *used,
                         const char *format, ...) {
    va_list args;
    int length;
    unsigned remaining;

    if (*used >= capacity) {
        return 0;
    }
    remaining = capacity - *used;
    va_start(args, format);
    length = vsnprintf(output + *used, (size_t)remaining, format, args);
    va_end(args);
    if (length < 0 || (unsigned)length >= remaining) {
        return 0;
    }
    *used += (unsigned)length;
    return 1;
}

static int parse_gain(const char *input, int *gain) {
    int value = 0;
    const unsigned char *cursor = (const unsigned char *)input;

    if (cursor == NULL || *cursor == '\0') {
        return 0;
    }
    while (*cursor != '\0') {
        if (*cursor < (unsigned char)'0' || *cursor > (unsigned char)'9') {
            return 0;
        }
        value = value * 10 + (int)(*cursor - (unsigned char)'0');
        if (value > 36) {
            return 0;
        }
        ++cursor;
    }
    *gain = value;
    return 1;
}

static void fft(double real[FFT_SIZE], double imag[FFT_SIZE]) {
    unsigned i;
    unsigned j = 0U;

    for (i = 1U; i < FFT_SIZE; ++i) {
        unsigned bit = FFT_SIZE >> 1U;
        while ((j & bit) != 0U) {
            j ^= bit;
            bit >>= 1U;
        }
        j ^= bit;
        if (i < j) {
            double temp = real[i];
            real[i] = real[j];
            real[j] = temp;
            temp = imag[i];
            imag[i] = imag[j];
            imag[j] = temp;
        }
    }

    for (i = 2U; i <= FFT_SIZE; i <<= 1U) {
        unsigned half = i >> 1U;
        unsigned base;
        double angle = -2.0 * PI / (double)i;
        double step_real = cos(angle);
        double step_imag = sin(angle);

        for (base = 0U; base < FFT_SIZE; base += i) {
            unsigned offset;
            double twiddle_real = 1.0;
            double twiddle_imag = 0.0;
            for (offset = 0U; offset < half; ++offset) {
                unsigned even = base + offset;
                unsigned odd = even + half;
                double odd_real = real[odd] * twiddle_real -
                                  imag[odd] * twiddle_imag;
                double odd_imag = real[odd] * twiddle_imag +
                                  imag[odd] * twiddle_real;
                double even_real = real[even];
                double even_imag = imag[even];

                real[even] = even_real + odd_real;
                imag[even] = even_imag + odd_imag;
                real[odd] = even_real - odd_real;
                imag[odd] = even_imag - odd_imag;

                {
                    double next_real = twiddle_real * step_real -
                                       twiddle_imag * step_imag;
                    twiddle_imag = twiddle_real * step_imag +
                                   twiddle_imag * step_real;
                    twiddle_real = next_real;
                }
            }
        }
    }
}

static int render_spectrum(const int16_t *pcm, unsigned frames,
                           char *output, unsigned capacity) {
    double real[FFT_SIZE];
    double imag[FFT_SIZE];
    double amplitude[FFT_BINS];
    double bars[SPECTRUM_BARS] = {0.0};
    double window_sum = 0.0;
    double gain_scale = pow(10.0, (double)display_gain_db / 20.0);
    double peak_frequency = 0.0;
    double peak_db = DB_FLOOR;
    double maximum = 0.0;
    unsigned peak_bin = 0U;
    unsigned i;

    if (pcm == NULL || frames != FFT_SIZE) {
        return 0;
    }

    for (i = 0U; i < FFT_SIZE; ++i) {
        double window = 0.5 - 0.5 * cos(2.0 * PI * (double)i /
                                        (double)(FFT_SIZE - 1U));
        real[i] = ((double)pcm[i] / 32768.0) * window;
        imag[i] = 0.0;
        window_sum += window;
    }
    fft(real, imag);

    for (i = 0U; i < FFT_BINS; ++i) {
        double factor = (i == 0U || i == FFT_SIZE / 2U) ? 1.0 : 2.0;
        amplitude[i] = factor * hypot(real[i], imag[i]) / window_sum;
        if (amplitude[i] > maximum) {
            maximum = amplitude[i];
            peak_bin = i;
        }

        {
            unsigned bar = (unsigned)(((unsigned long long)i *
                                       (unsigned long long)SPECTRUM_BARS) /
                                      (unsigned long long)(FFT_SIZE / 2U));
            double displayed = amplitude[i] * gain_scale;
            if (bar >= SPECTRUM_BARS) {
                bar = SPECTRUM_BARS - 1U;
            }
            if (displayed > bars[bar]) {
                bars[bar] = displayed;
            }
        }
    }

    if (maximum > 0.0) {
        double estimated_amplitude = maximum;
        double bin_offset = 0.0;
        if (peak_bin > 0U && peak_bin < FFT_SIZE / 2U) {
            double left = log(amplitude[peak_bin - 1U]);
            double center = log(amplitude[peak_bin]);
            double right = log(amplitude[peak_bin + 1U]);
            double denominator = left - 2.0 * center + right;
            if (fabs(denominator) > 1.0e-20) {
                bin_offset = 0.5 * (left - right) / denominator;
                if (bin_offset < -0.5) {
                    bin_offset = -0.5;
                } else if (bin_offset > 0.5) {
                    bin_offset = 0.5;
                }
                estimated_amplitude = exp(center -
                    0.25 * (left - right) * bin_offset);
            }
            peak_frequency = ((double)peak_bin + bin_offset) * 16000.0 /
                             (double)FFT_SIZE;
        } else {
            peak_frequency = (double)peak_bin * 16000.0 /
                             (double)FFT_SIZE;
        }
        peak_db = 20.0 * log10(estimated_amplitude);
        if (peak_db < DB_FLOOR) {
            peak_db = DB_FLOOR;
        } else if (peak_db > 0.0) {
            peak_db = 0.0;
        }
        if (estimated_amplitude < QUIET_AMPLITUDE) {
            peak_frequency = 0.0;
        }
    } else {
        peak_frequency = 0.0;
    }

    {
        unsigned used = 0U;
        if (!append_format(output, capacity, &used,
                           "{\"peak\":%.1f,\"spectrum\":[",
                           peak_frequency)) {
            output[0] = '\0';
            return 0;
        }
        for (i = 0U; i < SPECTRUM_BARS; ++i) {
            double value = bars[i];
            if (value > 1.0) {
                value = 1.0;
            }
            if (!append_format(output, capacity, &used, "%s%.3f",
                               i == 0U ? "" : ",", value)) {
                output[0] = '\0';
                return 0;
            }
        }
        if (!append_format(output, capacity, &used,
                           "],\"db\":%.1f,\"gain\":%d}",
                           peak_db, display_gain_db)) {
            output[0] = '\0';
            return 0;
        }
    }
    return 1;
}

int phonehw_session(const PhoneHost *host, const char *event,
                    const char *input, const int16_t *pcm, unsigned frames,
                    char *output, unsigned capacity) {
    (void)host;
    if (output == NULL || capacity == 0U) {
        return 1;
    }
    output[0] = '\0';
    if (event == NULL) {
        return 1;
    }
    if (strcmp(event, "pcm") == 0) {
        return render_spectrum(pcm, frames, output, capacity) ? 0 : 1;
    }
    if (strcmp(event, "event") == 0) {
        int gain;
        if (!parse_gain(input, &gain)) {
            return 1;
        }
        display_gain_db = gain;
        return 0;
    }
    if (strcmp(event, "create") == 0 || strcmp(event, "start") == 0 ||
        strcmp(event, "pause") == 0 || strcmp(event, "resume") == 0 ||
        strcmp(event, "stop") == 0 || strcmp(event, "destroy") == 0 ||
        strcmp(event, "tick") == 0) {
        return 0;
    }
    return 1;
}
