/* Data: extracted from the WhatsApp Web voip module, builds 67bc7cef (sep) and 44ef0533 (nov); the addresses of
   build nov that the decoder reads, named by role (recipes rodata and tables). */
package com.github.auties00.mlow.internal.tables;

/**
 * The arena address of every table the codec reads, named by the table's role.
 *
 * <p>This is the one place that knows where the module keeps a table: a static-data table by its address in build
 * {@code nov} (see {@link Tables#rodata(int)}), a table built at initialization by its index (see
 * {@link Tables#heap(int)}). A new build that moves a table changes this class only; the drift check of the
 * derivations proves that both pinned builds read the same bytes at these addresses.
 */
public final class TableRoles {
    /** The LSF codebooks: residual pointers, means, transforms and the cumulative tables of the indices. */
    public static final int LSF = Tables.heap(0);
    /** The high-band second-index tables. */
    public static final int HIGHBAND_SECOND = Tables.heap(4);
    /** The high-band first-index tables. */
    public static final int HIGHBAND_FIRST = Tables.heap(11);
    /** The pulse position and count tables. */
    public static final int PULSES = Tables.heap(15);
    /** The harmonic postfilter's 17-tap filters, one per pitch range. */
    public static final int HARMONIC_FILTERS = Tables.heap(27);
    /** The voiced parameter tables: the excitation transform at its start, the pulse gains further on. */
    public static final int VOICED = Tables.heap(28);
    /** The 3 x 16 transform of the voiced noise's correlations into spectral weights. */
    public static final int EXCITATION = VOICED;
    /** The pulse gains of voiced subframes, by gain index. */
    public static final int PULSE_GAIN_VOICED = VOICED + 3732;
    /** The pulse gains of other subframes, by shape index; half of one caps the unvoiced noise. */
    public static final int PULSE_GAIN = VOICED + 3868;
    /** The parameter tables of unvoiced frames. */
    public static final int UNVOICED = Tables.heap(29);
    /** The pitch contour tables. */
    public static final int PITCH = Tables.heap(30);
    /**
     * The output high-pass's cross-fade windows, after a four-byte header: 320 floats for a block of 320 samples, then
     * 160 for a block of 160.
     */
    public static final int HIGHPASS_FADES = Tables.heap(24);

    /** SILK's cosine table in Q12, 129 entries. */
    public static final int NLSF_COS = Tables.rodata(1152016);
    /** SILK's coefficient ordering of the order-16 NLSF conversion. */
    public static final int NLSF_ORDERING16 = Tables.rodata(1152288);
    /** SILK's coefficient ordering of the order-10 NLSF conversion. */
    public static final int NLSF_ORDERING10 = Tables.rodata(1152304);
    /** The module's coefficient ordering of NLSF conversions of other orders: the high band's order 4. */
    public static final int NLSF_ORDERING4 = Tables.rodata(1152314);
    /** The cumulative table of the high-band first index's entries. */
    public static final int HIGHBAND_FIRST_ENTRIES = Tables.rodata(1200992);
    /** The cumulative table of the high-band second index's entries. */
    public static final int HIGHBAND_SECOND_ENTRIES = Tables.rodata(1194888);
    /** The high-band contexts of unvoiced frames. */
    public static final int HIGHBAND_CONTEXT_UNVOICED = Tables.rodata(1194048);
    /** The high-band contexts of voiced frames. */
    public static final int HIGHBAND_CONTEXT_VOICED = Tables.rodata(1191648);
    /** The cumulative tables of the signal type, by context. */
    public static final int CDF_TYPE = Tables.rodata(1157344);
    /** The cumulative table of the first LSF index of a voiced frame. */
    public static final int CDF_LSF_FIRST_VOICED = Tables.rodata(1168752);
    /** The cumulative table of the first LSF index. */
    public static final int CDF_LSF_FIRST = Tables.rodata(1168800);
    /** The cumulative table of the first LSF index of a voiced frame that continues the previous one. */
    public static final int CDF_LSF_FIRST_VOICED_CONTINUED = Tables.rodata(1168848);
    /** The cumulative table of the first LSF index of a frame that continues the previous one. */
    public static final int CDF_LSF_FIRST_CONTINUED = Tables.rodata(1168896);
    /** The cumulative table of the LSF interpolation index. */
    public static final int CDF_INTERPOLATION = Tables.rodata(1156880);
    /** The most pulses per 320 samples, by context and layout. */
    public static final int MAX_PULSES = Tables.rodata(1157328);
    /** The long-term predictor's two taps per index (Q14, 16-bit), low-bitrate layout. */
    public static final int LTP_TAPS_LOW = Tables.rodata(1156000);
    /** The long-term predictor's two taps per index (Q14, 16-bit), wideband layout. */
    public static final int LTP_TAPS = Tables.rodata(1156336);
    /** The pitch contour windows. */
    public static final int CONTOUR_WINDOWS = Tables.rodata(1154608);
    /** The energy index scale. */
    public static final int ENERGY_SCALE = Tables.rodata(1201152);
    /** The energy shapes of four subframes. */
    public static final int ENERGY_SHAPES_4 = Tables.rodata(1201168);
    /** The energy shapes of two subframes. */
    public static final int ENERGY_SHAPES = Tables.rodata(1202064);
    /** The LSF prediction mean of voiced frames. */
    public static final int LSF_PREDICTION_MEAN_VOICED = Tables.rodata(1168624);
    /** The LSF prediction mean of other frames. */
    public static final int LSF_PREDICTION_MEAN = Tables.rodata(1168688);
    /** The LSF prediction weight, by signal type. */
    public static final int LSF_PREDICTION_WEIGHT = Tables.rodata(1168608);
    /** The minimum LSF distances of voiced frames, 17 entries. */
    public static final int LSF_MIN_DISTANCE_VOICED = Tables.rodata(1168944);
    /** The minimum LSF distances of other frames, 17 entries. */
    public static final int LSF_MIN_DISTANCE = Tables.rodata(1169024);
    /** The lower bounds of the second-stage LSF indices (signed bytes), by type, layout, first index and dimension. */
    public static final int LSF_INDEX_LOWER = Tables.rodata(1169104);
    /** The upper bounds of the second-stage LSF indices (signed bytes), laid out as {@link #LSF_INDEX_LOWER}. */
    public static final int LSF_INDEX_UPPER = Tables.rodata(1170192);
    /** The scale of the second-stage LSF residual, by type and layout. */
    public static final int LSF_RESIDUAL_SCALE = Tables.rodata(1171280);
    /** The LSF interpolation weights of one subframe, by index. */
    public static final int INTERPOLATION_1 = Tables.rodata(1157160);
    /** The LSF interpolation weights of two subframes, by index (2 floats each). */
    public static final int INTERPOLATION_2 = Tables.rodata(1157168);
    /** The LSF interpolation weights of four subframes, by index (4 floats each). */
    public static final int INTERPOLATION_4 = Tables.rodata(1157184);
    /** The comfort-noise interpolation weights of one subframe. */
    public static final int COMFORT_INTERPOLATION_1 = Tables.rodata(1157216);
    /** The comfort-noise interpolation weights of two subframes. */
    public static final int COMFORT_INTERPOLATION_2 = Tables.rodata(1157220);
    /** The comfort-noise interpolation weights of four subframes. */
    public static final int COMFORT_INTERPOLATION_4 = Tables.rodata(1157232);
    /**
     * The 16-tap half-sample interpolator of the adaptive codebook, all 16 taps as floats; the halves mirror each other
     * to within a few last bits, and the symmetric form of the filter reads only the first eight.
     */
    public static final int HALF_SAMPLE = Tables.rodata(1156800);
    /** The fixed first-order filter of the noise excitation's correlation (two floats). */
    public static final int NOISE_DECORRELATION = Tables.rodata(1156864);
    /** The low-bitrate output tilt, by signal type (two floats each). */
    public static final int LOW_RATE_TILT = Tables.rodata(1157248);
    /** The unvoiced pulse emphasis, by layout: a first-order FIR then a first-order IIR (16 bytes each). */
    public static final int PULSE_EMPHASIS = Tables.rodata(1157264);
    /** The three-tap shaping filter of the noise excitation. */
    public static final int SHAPE_FILTER = Tables.rodata(1157780);
    /** The subframe of each pulse position, in units of 16 (wideband) or 32 (low bitrate) samples. */
    public static final int PULSE_SUBFRAME = Tables.rodata(1157792);
    /** The output high-pass's fixed first-order section. */
    public static final int HIGHPASS = Tables.rodata(1434240);
    /** The LPC postfilter's bandwidth factors, by layout and signal type (two floats each). */
    public static final int POSTFILTER_FACTORS = Tables.rodata(1204720);
    /** The 10-tap filter that measures the low band for the high band's levels. */
    public static final int HIGHBAND_MEASURE = Tables.rodata(1157104);
    /** The high band's 4-tap shaping filter of the envelope's impulse response. */
    public static final int HIGHBAND_SHAPE = Tables.rodata(1157072);
    /** The high band's first-order output filter (two floats). */
    public static final int HIGHBAND_OUTPUT = Tables.rodata(1157088);
    /** The scale of the high band's level exponent, by signal type, layout and frame length. */
    public static final int HIGHBAND_LEVEL_SCALE = Tables.rodata(1201120);
    /** The allpass section of the bands' sum (three floats, the first 1). */
    public static final int MERGE_ALLPASS_EVEN = Tables.rodata(1156888);
    /** The allpass section of the bands' difference (three floats, the first 1). */
    public static final int MERGE_ALLPASS_ODD = Tables.rodata(1156900);
    /** The cutoff-12000 low-pass of the high band: two 3-tap FIRs, a gap of eight bytes, two 2-pole IIRs. */
    public static final int CUTOFF_LOWPASS = Tables.rodata(1245808);
    /** The 32-to-48 kHz upsampler's two first-order allpass coefficients. */
    public static final int UPSAMPLE_ALLPASS = Tables.rodata(1156912);
    /** The CELT mode's MDCT twiddles, 1800 floats (reached through the mode's pointers). */
    public static final int CELT_MDCT_TWIDDLES = Tables.rodata(1205744);
    /** The CELT mode's FFT twiddles, 480 complex values (reached through the mode's pointers). */
    public static final int CELT_FFT_TWIDDLES = Tables.rodata(1214704);
    /** The 32-to-48 kHz upsampler's three 12-tap phases, 48 bytes apart. */
    public static final int UPSAMPLE_PHASES = Tables.rodata(1156928);

    private TableRoles() {
    }
}
