package dev.statehelm.api.demo;

import dev.statehelm.api.AuthMode;
import dev.statehelm.api.StatehelmAuthProperties;
import org.springframework.core.env.Environment;

/** Refuses to start demo mode in unsafe configurations. Constructing the bean performs the checks. */
public final class DemoStartupValidator {

    public DemoStartupValidator(DemoProperties demo, StatehelmAuthProperties auth, Environment env) {
        validate(demo, auth.mode(), env.getProperty("statehelm.targets.allow-private-addresses", Boolean.class, false),
                env.getProperty("statehelm.sqs.enabled", Boolean.class, false));
    }

    /** Throws {@link IllegalStateException} when demo mode is combined with an unsafe setting. */
    public static void validate(DemoProperties demo, AuthMode mode, boolean allowPrivateAddresses, boolean sqsEnabled) {
        if (!demo.enabled()) {
            return;
        }
        if (allowPrivateAddresses) {
            throw new IllegalStateException("statehelm.demo.enabled=true cannot be combined with "
                    + "statehelm.targets.allow-private-addresses=true (it would open SSRF to the private network)");
        }
        if (mode == AuthMode.DEV_BYPASS && !demo.allowAnonymous()) {
            throw new IllegalStateException("statehelm.demo.enabled=true with auth mode DEV_BYPASS needs "
                    + "statehelm.demo.allow-anonymous=true to be set explicitly (the public demo has no SigV4 "
                    + "credentials; its protection is the demo guards), or set STATEHELM_AUTH_MODE=SIGV4");
        }
        if (sqsEnabled) {
            throw new IllegalStateException("statehelm.demo.enabled=true requires statehelm.sqs.enabled=false");
        }
    }
}
