package net.lckx.garmin;

import java.lang.reflect.Method;
import java.nio.file.Path;

import net.lckx.garmin.DescribeGarminFile.Activity;
import net.lckx.garmin.DescribeGarminFile.ActivityFiles;
import net.lckx.garmin.DescribeGarminFile.FitFile;
import net.lckx.garmin.DescribeGarminFile.FitMessage;

/** Builds FIT files in memory for the swim tests: raw field values as a watch would write them. */
final class Fits {
    private Fits() {}

    static FitFile file(Iterable<FitMessage> messages) {
        try {
            FitFile f = new FitFile();
            Method add = FitFile.class.getDeclaredMethod("add", FitMessage.class);
            add.setAccessible(true);
            for (FitMessage m : messages) add.invoke(f, m);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A message with raw values: field number, value, field number, value, … */
    static FitMessage msg(int global, double... fieldsAndValues) {
        FitMessage m = new FitMessage(global);
        for (int i = 0; i + 1 < fieldsAndValues.length; i += 2) m.fields.put((int) fieldsAndValues[i], fieldsAndValues[i + 1]);
        return m;
    }

    /** A pool length: active or a rest, its time in seconds and its strokes. */
    static FitMessage length(boolean active, double seconds, double strokes) {
        return msg(101, 12, active ? 1 : 0, 4, seconds * 1000, 5, strokes);
    }

    /** A session of a pool swim in a pool of this many metres. */
    static FitMessage poolSession(double pool) {
        return msg(18, 44, pool * 100);
    }

    /** A lap over the lengths first .. first + count - 1. */
    static FitMessage lap(int first, int count) {
        return msg(19, 35, first, 32, count);
    }

    static Activity activity(String sport, FitFile fit, Path fitPath) {
        Activity a = new Activity();
        a.sport = sport;
        a.fit = fit;
        if (fitPath != null) {
            String base = fitPath.getFileName().toString().replaceFirst("\\.fit$", "");
            a.files = new ActivityFiles(base, 1, base.substring(base.lastIndexOf('_') + 1), fitPath, null, null, null);
        }
        return a;
    }
}
