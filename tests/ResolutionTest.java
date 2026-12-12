package dev.spectralgi;

/** Checks dynamic resolution after its real cooldown. Run with the mod jar on the class path. */
public final class ResolutionTest {
    public static void main(String[] args) throws InterruptedException {
        System.setProperty("spectralgi.adaptive", "true");
        System.setProperty("spectralgi.budgetMs", "15");
        Resolution resolution = new Resolution();
        int width = resolution.width(1280, 320, 0);
        Thread.sleep(1350);
        for (int i = 0; i < 60; i++) {
            width = resolution.width(1280, 320, i == 45 ? 250 : 14.9);
            if (width != 1280) throw new AssertionError("A single stall changed the width");
        }
        for (int i = 0; i < 60; i++) width = resolution.width(1280, 320, 250);
        if (width >= 1280 || width < 320) throw new AssertionError("Overloaded width: " + width);
        resolution.reset();
        if (resolution.width(1280, 320, 250) != 1280)
            throw new AssertionError("A new viewport inherited the old width at the same ceiling");
        System.out.println("PASS sustained overload lowered the internal width to " + width);
    }
}
