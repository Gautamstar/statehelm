package dev.statehelm.app;

import dev.statehelm.targets.SqsPort;
import java.net.URI;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

/** {@link SqsPort} backed by the AWS SDK v2 {@link SqsClient}. */
public class AwsSqsPort implements SqsPort {

    private final SqsClient client;
    private final boolean allowHttp;

    /**
     * @param client SDK client used for sending
     * @param allowHttp whether plain http queue URLs are accepted (only with an endpoint override)
     */
    public AwsSqsPort(SqsClient client, boolean allowHttp) {
        this.client = client;
        this.allowHttp = allowHttp;
    }

    @Override
    public void sendMessage(String queueUrl, String body) {
        validate(queueUrl);
        client.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(body).build());
    }

    private void validate(String queueUrl) {
        URI uri;
        try {
            uri = URI.create(queueUrl);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("Invalid SQS queue URL", e);
        }
        String scheme = uri.getScheme();
        boolean ok = "https".equalsIgnoreCase(scheme) || (allowHttp && "http".equalsIgnoreCase(scheme));
        if (!ok || uri.getHost() == null) {
            throw new IllegalArgumentException("SQS queue URL must be https"
                    + (allowHttp ? " or http" : "") + ": " + queueUrl);
        }
    }
}
