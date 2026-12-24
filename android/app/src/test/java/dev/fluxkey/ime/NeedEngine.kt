package dev.fluxkey.ime

import org.junit.Assume.assumeNoException

/** Skips the test where the host build of `libfluxkey` is missing. CI has built it, so there that is a failure. */
internal fun needEngine() = try {
    NativeEngine().close()
} catch (e: LinkageError) {
    if (System.getenv("CI") != null) throw e
    assumeNoException("libfluxkey is not built for this machine", e)
}
