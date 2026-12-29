package io.github.sandy5544.music;

import org.junit.Test;

public class LibraryAudioTest {
    @Test public void trackIdentity() { PlaybackChecks.matching(); }
    @Test public void privateByDefault() { PlaybackChecks.privacy(); }
    @Test public void resolutionAndPriority() { PlaybackChecks.resolver(); }
    @Test public void rejectsUnsafeOrAmbiguousSources() { PlaybackChecks.fallback(); }
    @Test public void timestampAndPcmWindow() { PlaybackChecks.pcm(); }
}
