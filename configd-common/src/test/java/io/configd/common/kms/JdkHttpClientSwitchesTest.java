package io.configd.common.kms;

import org.junit.jupiter.api.Test;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdkHttpClientSwitchesTest {

    private static JdkHttpClientSwitches.Sources sources(List<String> launch, Map<String, String> live,
                                                         Map<String, String> net) {
        return new JdkHttpClientSwitches.Sources() {
            @Override
            public String liveProperty(String name) {
                return live.get(name);
            }

            @Override
            public List<String> launchArguments() {
                return launch;
            }

            @Override
            public String netProperty(String name) {
                return net.get(name);
            }
        };
    }

    private static final String HV = JdkHttpClientSwitches.DISABLE_HOSTNAME_VERIFICATION;
    private static final String LOG = JdkHttpClientSwitches.LOG;

    @Test
    void aSwitchSetAtLaunchCountsEvenAfterTheLivePropertyIsCleared() {
        // The JDK reads the switch once; clearing the property afterwards leaves verification off.
        assertTrue(JdkHttpClientSwitches.hostnameVerificationDisabled(
                sources(List.of("-Xmx1g", "-D" + HV + "=true"), Map.of(), Map.of())));
        assertTrue(JdkHttpClientSwitches.hostnameVerificationDisabled(
                sources(List.of("-D" + HV), Map.of(), Map.of())), "-Dname with no value reads as empty: disabled");
        assertTrue(JdkHttpClientSwitches.secretLoggingEnabled(
                sources(List.of("-D" + LOG + "=errors,headers"), Map.of(), Map.of())));
    }

    @Test
    void theLivePropertyAndNetPropertiesCountToo() {
        assertTrue(JdkHttpClientSwitches.hostnameVerificationDisabled(sources(List.of(), Map.of(HV, ""), Map.of())));
        assertTrue(JdkHttpClientSwitches.hostnameVerificationDisabled(sources(List.of(), Map.of(), Map.of(HV, "TRUE"))));
        assertTrue(JdkHttpClientSwitches.secretLoggingEnabled(sources(List.of(), Map.of(), Map.of(LOG, "all"))));
    }

    @Test
    void valuesTheJdkReadsAsOffAreOff() {
        assertFalse(JdkHttpClientSwitches.hostnameVerificationDisabled(sources(List.of("-D" + HV + "=false",
                "-D" + HV + "x=true"), Map.of(HV, "no"), Map.of())));
        assertFalse(JdkHttpClientSwitches.secretLoggingEnabled(sources(List.of("-D" + LOG + "=errors,requests"),
                Map.of(LOG, "ssl,trace,channel"), Map.of())));
        assertEquals(List.of("a", "b", "c"), JdkHttpClientSwitches.values(HV,
                sources(List.of("-D" + HV + "=a"), Map.of(HV, "b"), Map.of(HV, "c"))));
    }

    @Test
    void logCategoriesThatPrintHeadersOrBodiesAreRecognised() {
        for (String v : new String[]{"headers", "all", "errors,headers", " HEADERS ", "content", "frames",
                "frames:control:data", "requests,all"}) {
            assertTrue(JdkHttpClientSwitches.logValueExposesSecrets(v), v);
        }
        for (String v : new String[]{null, "", "errors", "requests", "errors,requests", "ssl", "trace", "channel"}) {
            assertFalse(JdkHttpClientSwitches.logValueExposesSecrets(v), String.valueOf(v));
        }
    }

    @Test
    void theFreshDefaultTrustIgnoresAContextInstalledWithSetDefault() throws Exception {
        SSLContext original = SSLContext.getDefault();
        SSLContext trustAll = SSLContext.getInstance("TLS");
        X509TrustManager permissive = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        trustAll.init(null, new TrustManager[]{permissive}, null);
        try {
            SSLContext.setDefault(trustAll);
            SSLContext fresh = JdkHttpClientSwitches.jdkDefaultTrust();
            assertFalse(fresh == SSLContext.getDefault(), "a fresh context, not the installed default");
            assertEquals("HTTPS", JdkHttpClientSwitches.verifyingHostnames(fresh).getEndpointIdentificationAlgorithm());
        } finally {
            SSLContext.setDefault(original);
        }
    }
}
