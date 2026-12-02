package dev.statehelm.engine;

import dev.statehelm.targets.InvocationRequest;
import dev.statehelm.targets.InvocationResult;
import dev.statehelm.targets.TaskInvoker;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** Scriptable {@link TaskInvoker} that records every request. */
final class FakeInvoker implements TaskInvoker {

    final List<InvocationRequest> requests = new CopyOnWriteArrayList<>();
    Function<InvocationRequest, InvocationResult> handler =
            r -> new InvocationResult.Success(r.payloadJson());

    @Override
    public InvocationResult invoke(InvocationRequest request) {
        requests.add(request);
        return handler.apply(request);
    }
}
