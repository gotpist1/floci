package io.floci.aws.services.lambda;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The image a function's code is: the repository at the digest its tag had when the code was set. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaResolvedImageUriTest {

    private static final String REGION = "us-west-2";
    private static final String REPOSITORY = "000000000000.dkr.ecr.us-west-2.amazonaws.com/lambda_test";
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final String NEWER_DIGEST = "sha256:" + "b".repeat(64);

    private LambdaService service;
    private EcrService ecr;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        ecr = mock(EcrService.class);
        service = new LambdaService(new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()),
                new WarmPool(), new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                new RegionResolver(REGION, "000000000000"), storageFactory, null, ecr);
    }

    private void holding(String tag, String digest) {
        when(ecr.imageDigestIfRegistryRunning("lambda_test", tag, "000000000000", REGION))
                .thenReturn(Optional.of(digest));
    }

    private Map<String, Object> imageRequest(String name, String imageUri) {
        Map<String, Object> request = new HashMap<>();
        request.put("FunctionName", name);
        request.put("PackageType", "Image");
        request.put("Role", "arn:aws:iam::000000000000:role/test-role");
        request.put("Code", Map.of("ImageUri", imageUri));
        return request;
    }

    @Test
    void aTagResolvesToTheRepositoryAtTheDigestItHas() {
        holding("5.3.3", DIGEST);

        LambdaFunction fn = service.createFunction(REGION, imageRequest("tagged", REPOSITORY + ":5.3.3"));

        assertEquals(REPOSITORY + ":5.3.3", fn.getImageUri());
        assertEquals(REPOSITORY + "@" + DIGEST, fn.getResolvedImageUri());
    }

    @Test
    void aDigestIsTakenAsGivenWithoutAskingEcr() {
        LambdaFunction fn = service.createFunction(REGION, imageRequest("pinned", REPOSITORY + "@" + DIGEST));

        assertEquals(REPOSITORY + "@" + DIGEST, fn.getResolvedImageUri());
        verify(ecr, never()).imageDigestIfRegistryRunning(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aTagMovedLaterDoesNotMoveTheFunction() {
        holding("5.3.3", DIGEST);
        service.createFunction(REGION, imageRequest("stays", REPOSITORY + ":5.3.3"));

        holding("5.3.3", NEWER_DIGEST);

        assertEquals(REPOSITORY + "@" + DIGEST, service.getFunction(REGION, "stays").getResolvedImageUri());
    }

    @Test
    void updatingTheCodeResolvesTheNewImage() {
        holding("5.3.3", DIGEST);
        holding("5.4.0", NEWER_DIGEST);
        service.createFunction(REGION, imageRequest("updated", REPOSITORY + ":5.3.3"));

        LambdaFunction fn = service.updateFunctionCode(REGION, "updated", new HashMap<>(Map.of("ImageUri", REPOSITORY + ":5.4.0")));

        assertEquals(REPOSITORY + "@" + NEWER_DIGEST, fn.getResolvedImageUri());
    }

    @Test
    void aPublishedVersionKeepsTheImageItWasCutWith() {
        holding("5.3.3", DIGEST);
        holding("5.4.0", NEWER_DIGEST);
        service.createFunction(REGION, imageRequest("versioned", REPOSITORY + ":5.3.3"));
        LambdaFunction version = service.publishVersion(REGION, "versioned", null);

        service.updateFunctionCode(REGION, "versioned", new HashMap<>(Map.of("ImageUri", REPOSITORY + ":5.4.0")));

        assertEquals(REPOSITORY + "@" + DIGEST, version.getResolvedImageUri());
    }

    @Test
    void anImageEcrDoesNotHoldLeavesTheFunctionWithoutADigest() {
        when(ecr.imageDigestIfRegistryRunning(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());

        LambdaFunction fn = service.createFunction(REGION, imageRequest("absent", REPOSITORY + ":1"));

        assertNull(fn.getResolvedImageUri());
    }

    @Test
    void anEcrThatFailsDoesNotFailTheFunction() {
        when(ecr.imageDigestIfRegistryRunning(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("registry unavailable"));

        LambdaFunction fn = service.createFunction(REGION, imageRequest("failing", REPOSITORY + ":1"));

        assertNull(fn.getResolvedImageUri());
    }

    @Test
    void anImageOfAnotherAccountOrOutsideEcrIsNotResolved() {
        LambdaFunction other = service.createFunction(REGION, imageRequest("other",
                "123456789012.dkr.ecr.us-west-2.amazonaws.com/lambda_test:5.3.3"));
        LambdaFunction outside = service.createFunction(REGION, imageRequest("outside", "public.ecr.aws/lambda/nodejs:20"));

        assertNull(other.getResolvedImageUri());
        assertNull(outside.getResolvedImageUri());
        verify(ecr, never()).imageDigestIfRegistryRunning(anyString(), anyString(), anyString(), anyString());
    }
}
