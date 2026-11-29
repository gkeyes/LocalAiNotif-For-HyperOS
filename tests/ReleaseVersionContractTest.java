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
        check(version.matches("[0-9]{1,9}(?:\\.[0-9]{1,9}){2}\\.[1-9][0-9]{0,8}")
                        && version.equals(Config.MODULE_VERSION_NAME),
                "APK and module report the same four-part fork version");
        int versionCode = Integer.parseInt(manifest.getAttributeNS(android, "versionCode"));
        check(versionCode == Config.MODULE_VERSION_CODE && versionCode > 31,
                "manifest and module agree on a higher version code than fix4");
        check(ReleaseUpdate.isNewerOnThisChannel("v" + version, "2.1.2-mimo-fix4"),
                "the new fork build is newer than the final numbered fix build");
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
        check(ReleaseUpdate.isNewerOnThisChannel("v2.1.2.1", "2.1.2-mimo-fix4")
                        && !ReleaseUpdate.isNewerOnThisChannel("v2.1.2-mimo-fix4", "2.1.2.1"),
                "a four-part release supersedes legacy fix releases with the same base");
        check(ReleaseUpdate.isNewerOnThisChannel("v2.1.2.10", "2.1.2.9")
                        && !ReleaseUpdate.isNewerOnThisChannel("v2.1.2.9", "2.1.2.10"),
                "the fourth part compares numerically in either direction");
        check(ReleaseUpdate.isNewerOnThisChannel("v2.1.3.1", "2.1.2.999999999"),
                "a higher base version wins regardless of the old fourth part");
        check(!ReleaseUpdate.isNewerOnThisChannel("v99.0.0.0", version)
                        && !ReleaseUpdate.isNewerOnThisChannel("v99.0.0.1000000000", version)
                        && !ReleaseUpdate.isNewerOnThisChannel("v99.0.0.1-mimo", version),
                "zero, overflowing or mixed four-part versions are not accepted");
    }
}
