package htsjdk.samtools.util;

import htsjdk.HtsjdkTest;
import java.util.Locale;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class FormatUtilTest extends HtsjdkTest {

    @DataProvider(name = "locales")
    public Object[][] locales() {
        return new Object[][] {{Locale.US}, {Locale.FRANCE}, {Locale.GERMANY}, {new Locale("ar", "EG")}};
    }

    @Test(dataProvider = "locales")
    public void testFormatIsIndependentOfDefaultLocale(final Locale locale) {
        final Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(locale);
            final FormatUtil formatter = new FormatUtil();
            Assert.assertEquals(formatter.format(0.5d), "0.5");
            Assert.assertEquals(formatter.format(1234567.25f), "1234567.25");
            Assert.assertEquals(formatter.format(1234567L), "1234567");
            Assert.assertEquals(formatter.parseDouble(formatter.format(0.123456d)), 0.123456d);
        } finally {
            Locale.setDefault(saved);
        }
    }
}
