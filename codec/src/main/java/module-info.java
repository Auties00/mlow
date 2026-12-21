/**
 * A pure-Java implementation of the MLow voice codec: mono or stereo speech at 8 to 48 kHz in frames of 10 to 120 ms,
 * decoded and encoded so that its packets interoperate with WhatsApp's.
 *
 * <p>The codec plugs into Smalt's codec contracts. The module needs no launch option.
 */
module com.github.auties00.mlow {
    requires transitive com.github.auties00.smalt;
    requires static com.github.auties00.smalt.aot;

    exports com.github.auties00.mlow;
}
