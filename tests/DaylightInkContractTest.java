package io.github.internetbugs.localainotif;

/** Exact approved light-card profile; no framework, screen capture, or notification data needed. */
public final class DaylightInkContractTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
    private static void near(float a, float b, String what) { check(Math.abs(a-b) < .002f, what); }
    private static double channel(int c) {
        double v = (c & 255) / 255.; return v <= .04045 ? v / 12.92 : Math.pow((v+.055)/1.055, 2.4);
    }
    public static void main(String[] args) {
        for (float density : new float[]{1f, 2f, 2.625f, 4f}) for (float widthDp : new float[]{24f, 120f, 240f, 452f, 1440f}) {
            float w = widthDp * density, band = DaylightInk.bandWidth(w, density), dp = band / density;
            near(dp, Math.max(114f, .72f * widthDp), "optical band in dp");
            float oldRef = Math.max(76f * density, .46f*w);
            for (float t : new float[]{0f,.05f,.23f,.5f,.8f,1f}) {
                float x = DaylightInk.center(w, density, t, false);
                near(x, -.4f*oldRef + (w+.8f*oldRef)*t, "original motion clock/track");
                near(DaylightInk.center(w, density, t, true), w-x, "RTL mirrored");
            }
            float[] s = DaylightInk.stops(dp);
            near(s[0],0f,"tail"); near(s[s.length-1],1f,"end");
            for (int i=1;i<s.length;i++) check(s[i]>s[i-1], "ordered stops, including short notifications");
            near((s[10]-s[9])*dp, Math.min(8f,Math.max(3f,.033f*dp)), "bounded bright seam");
            near((s[12]-s[11])*dp, Math.min(10f,Math.max(5f,.044f*dp)), "bounded dark edge");
            for(boolean warm:new boolean[]{false,true}) {
                int[] colors=DaylightInk.colors(warm);
                check(colors.length==s.length && colors[0]>>>24==0 && colors[colors.length-1]>>>24==0,"transparent ends");
                check(colors[4]==(warm?0xffc60079:0xff0050ff) && colors[9]==(warm?0xffffaa32:0xff42ceee)
                        && colors[11]==(warm?0xff380d2c:0xff17113f),"approved body, flash, lip");
                for(int i: new int[]{3,4,5,6,7,8,11,12}) {
                    int c=colors[i]; double l=.2126*channel(c>>>16)+.7152*channel(c>>>8)+.0722*channel(c);
                    check((c>>>24)==255 && 1.05/(l+.05)>4.5,"opaque/readable main body against white");
                }
            }
        }
        near(DaylightInk.gate(0f),0f,"cycle starts clear"); near(DaylightInk.gate(1f),0f,"cycle ends clear");
        near(DaylightInk.gate(.0325f),.5f,"smooth entry"); near(DaylightInk.gate(.9675f),.5f,"smooth exit");
        for (float t : new float[]{.07f,.24f,.5f,.8f,.93f}) near(DaylightInk.gate(t),1f,"no washed-out tail");
        check(DaylightInk.coverageColor(0x99123456)==0xff123456 && DaylightInk.coverageColor(0x00123456)==0x00123456,
                "secondary colour does not dim the stencil; transparent ink stays hidden");
        System.out.println("PASS daylight ink: approved palettes, readable body, bounded seam, both directions, timing and mask opacity");
    }
}
