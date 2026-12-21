/**
 * Decodes and encodes MLow, WhatsApp's low-bitrate voice codec.
 *
 * <p>The API is the raw codec kernel: mono or stereo PCM in and out at 16 kHz or, resampled, at 8, 24 and 48 kHz
 * (the encoder also takes 12 kHz), in frames of 10, 20, 60 or 120 ms; per-frame decode, concealment and recovery from
 * in-band redundancy ({@link MlowDecoder}), for every packet an MLow stream carries: MLow of one or two coded channels,
 * coded at 16 kHz or at 32 kHz with a high band, and CELT; per-frame encode into MLow packets ({@link MlowEncoder}) with the voice activity and discontinuous
 * transmission outcome of each frame ({@link MlowEncodeResult}) and the settings a call changes while it runs
 * (bitrate, complexity, in-band FEC, DTX and the voice detector's tuning; {@link MlowEncoderOptions}); and packet and
 * TOC helpers over plain arrays, which also read what each encoded packet announces. The postfilter and the high
 * band's cutoff are decoder options ({@link MlowDecoderOptions}), not separate stages. Transport framing (RTP,
 * redundancy packing) is left to the caller.
 *
 * <p>Both codecs also implement Smalt's pulled audio codec contracts. Every call that decodes or encodes answers an
 * interrupt of its thread: a call that ends with {@link InterruptedException} has no effect.
 *
 * <p>Unless otherwise noted, passing a null argument to a constructor or method in any class or interface in this
 * package will cause a {@code NullPointerException} to be thrown. The {@code @param} definition summarizes the null
 * behavior; {@code @throws NullPointerException} is not documented on each method. Methods that take an object and
 * return a boolean return {@code false} for null.
 */
package com.github.auties00.mlow;
