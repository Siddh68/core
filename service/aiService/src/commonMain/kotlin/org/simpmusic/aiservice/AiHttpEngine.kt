package org.simpmusic.aiservice

import io.ktor.client.engine.HttpClientEngine

/**
 * The HTTP engine the AI client must use, or null for the library's own pick. On iOS the pick can
 * land on CIO (also in the app), which cannot do TLS on Kotlin/Native — every request then failed
 * with "TLS sessions are not supported on Native platform" — so iOS pins Darwin (NSURLSession).
 */
internal expect fun aiHttpEngine(): HttpClientEngine?
