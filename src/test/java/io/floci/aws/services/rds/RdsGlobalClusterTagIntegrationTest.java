package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * A global cluster is not in a region, so its ARN names none ({@code arn:aws:rds::<account>:global-cluster:<id>}).
 * Tagging it by that ARN was refused as "not in region", and a global cluster had no tag handle at all, so the
 * terraform provider could not update the tags of an {@code aws_rds_global_cluster} after creating it.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsGlobalClusterTagIntegrationTest {

    private static final String ID = "tag-test-global";
    private static final String ARN = "arn:aws:rds::000000000000:global-cluster:" + ID;

    private static void createGlobalCluster() {
        rds("CreateGlobalCluster")
                .formParam("GlobalClusterIdentifier", ID)
                .formParam("Engine", "aurora-postgresql")
                .formParam("Tags.Tag.1.Key", "team")
                .formParam("Tags.Tag.1.Value", "data")
                .when().post("/").then().statusCode(200);
    }

    @AfterEach
    void cleanUp() {
        rds("DeleteGlobalCluster").formParam("GlobalClusterIdentifier", ID).when().post("/");
    }

    @Test
    void aGlobalClusterIsTaggedByItsRegionlessArn() {
        createGlobalCluster();

        rds("AddTagsToResource")
                .formParam("ResourceName", ARN)
                .formParam("Tags.Tag.1.Key", "owner")
                .formParam("Tags.Tag.1.Value", "forerunners")
                .when().post("/").then().statusCode(200);

        rds("ListTagsForResource").formParam("ResourceName", ARN)
                .when().post("/").then().statusCode(200)
                .body(containsString("<Key>team</Key>"))
                .body(containsString("<Key>owner</Key>"))
                .body(containsString("<Value>forerunners</Value>"));
    }

    @Test
    void tagsOfAGlobalClusterCanBeRemoved() {
        createGlobalCluster();

        rds("RemoveTagsFromResource")
                .formParam("ResourceName", ARN)
                .formParam("TagKeys.member.1", "team")
                .when().post("/").then().statusCode(200);

        rds("ListTagsForResource").formParam("ResourceName", ARN)
                .when().post("/").then().statusCode(200)
                .body(not(containsString("<Key>team</Key>")));
    }

    @Test
    void anUnknownGlobalClusterIsNotFound() {
        rds("AddTagsToResource")
                .formParam("ResourceName", "arn:aws:rds::000000000000:global-cluster:no-such-global")
                .formParam("Tags.Tag.1.Key", "k")
                .formParam("Tags.Tag.1.Value", "v")
                .when().post("/").then().statusCode(404)
                .body(containsString("GlobalClusterNotFoundFault"));
    }

    @Test
    void aRegionlessArnOfAnotherTypeIsStillRefused() {
        rds("AddTagsToResource")
                .formParam("ResourceName", "arn:aws:rds::000000000000:cluster:some-cluster")
                .formParam("Tags.Tag.1.Key", "k")
                .formParam("Tags.Tag.1.Value", "v")
                .when().post("/").then().statusCode(400)
                .body(containsString("is not in region"));
    }
}
