package md.routebridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.*;

final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final int limit;
    private final CompletableFuture<byte[]> result=new CompletableFuture<>();
    private final ByteArrayOutputStream output=new ByteArrayOutputStream();
    private Flow.Subscription subscription;

    private BoundedBody(int limit) { this.limit=limit; }
    static HttpResponse.BodyHandler<byte[]> handler(int limit) { return info -> new BoundedBody(limit); }

    @Override public CompletionStage<byte[]> getBody() { return result; }
    @Override public void onSubscribe(Flow.Subscription sub) { subscription=sub;sub.request(1); }
    @Override public void onNext(List<ByteBuffer> buffers) {
        for (ByteBuffer buffer:buffers) {
            if (buffer.remaining()>limit-output.size()) {
                subscription.cancel();
                result.completeExceptionally(new IOException("HTTP_BODY_LIMIT"));
                return;
            }
            byte[] bytes=new byte[buffer.remaining()];
            buffer.get(bytes);
            output.writeBytes(bytes);
        }
        subscription.request(1);
    }
    @Override public void onError(Throwable error) { result.completeExceptionally(error); }
    @Override public void onComplete() { result.complete(output.toByteArray()); }
}
