package androidx.media3.transformer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import androidx.media3.common.VideoGraph;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public final class KlippGraphStartupTest {
  private final List<String> calls = new ArrayList<>();

  private VideoGraph graph(int failAt) {
    return (VideoGraph)
        Proxy.newProxyInstance(
            VideoGraph.class.getClassLoader(),
            new Class<?>[] {VideoGraph.class},
            (proxy, method, args) -> {
              if (method.getName().equals("registerInput")) {
                int index = (Integer) args[0];
                calls.add("input " + index);
                if (index == failAt) {
                  throw new IllegalStateException();
                }
              } else {
                calls.add(method.getName());
              }
              return null;
            });
  }

  @Test
  public void allLayersRegisteredBeforeFirstLoaderCanQueueEvenWithAudioGap() throws Exception {
    VideoSampleExporter.klippInitializeGraph(graph(-1), Arrays.asList(0, 1, 3));
    assertEquals(Arrays.asList("initialize", "input 0", "input 1", "input 3"), calls);
  }

  @Test
  public void partialRegistrationReleasesGraph() {
    assertThrows(
        IllegalStateException.class,
        () -> VideoSampleExporter.klippInitializeGraph(graph(1), Arrays.asList(0, 1, 2)));
    assertEquals(Arrays.asList("initialize", "input 0", "input 1", "release"), calls);
  }
}
