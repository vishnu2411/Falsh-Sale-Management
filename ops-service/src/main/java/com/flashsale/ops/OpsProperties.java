package com.flashsale.ops;

import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Explained in application.yml. */
@ConfigurationProperties("flashsale.ops")
record OpsProperties(String token, String prometheusUrl, String lokiUrl, ZoneId timeZone) {
}
