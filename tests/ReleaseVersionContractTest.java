package io.github.internetbugs.localainotif;

import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/** Version metadata and the in-app updater must agree on the user's independent release channel. */
public final class ReleaseVersionContractTest {
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Element manifest = factory.newDocumentBuilder().parse(Path.of(args[0]).toFile()).getDocumentElement();
        String android = "http://schemas.android.com/apk/res/android";
        String version = manifest.getAttributeNS(android, "versionName");
        check(version.matches("[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}-mimo(?:-fix[1-9][0-9]{0,8})?")
                        && version.equals(Config.MODULE_VERSION_NAME),
                "APK and module report the same MiMo channel version");
        check(Integer.parseInt(manifest.getAttributeNS(android, "versionCode")) == Config.MODULE_VERSION_CODE,
                "manifest and module use the same integer version code");
        check(!ReleaseUpdate.isNewerOnThisChannel("v" + version, version), "installed release is not offered again");
        check(ReleaseUpdate.isNewerOnThisChannel("v2.10.0-mimo", "2.9.9-mimo"), "version parts compare numerically");
        check(!ReleaseUpdate.isNewerOnThisChannel("v99.0.0", version), "upstream version is not an update");
        check(!ReleaseUpdate.isNewerOnThisChannel("v99.0.0-mimo-debug", version), "other suffixes do not cross channels");
        check(!ReleaseUpdate.isNewerOnThisChannel("v99.0.0-mimo", "2.1.2"), "original app does not enter this channel");
        check(!ReleaseUpdate.isNewerOnThisChannel("v99999999999.0.0-mimo", version), "malformed numeric tag is rejected");
        check(ReleaseUpdate.isNewerOnThisChannel("v2.1.2-mimo-fix1", "2.1.2-mimo")
                        && !ReleaseUpdate.isNewerOnThisChannel("v2.1.2-mimo", "2.1.2-mimo-fix1"),
                "fix1 is newer than the base build and never offers a downgrade");
        check(ReleaseUpdate.isNewerOnThisChannel("v2.1.2-mimo-fix10", "2.1.2-mimo-fix9"),
                "fix numbers compare numerically");
        check(ReleaseUpdate.isNewerOnThisChannel("v2.1.3-mimo", "2.1.2-mimo-fix10"),
                "a newer core version supersedes fixes to the old core");
        check(!ReleaseUpdate.isNewerOnThisChannel("v99.0.0-mimo-fix0", version),
                "invalid fix suffix is rejected");
    }
}
