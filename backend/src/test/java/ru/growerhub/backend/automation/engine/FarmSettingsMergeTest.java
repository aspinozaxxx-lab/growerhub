package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class FarmSettingsMergeTest {
    private final ObjectMapper mapper=new ObjectMapper();
    private ObjectNode data(String value) throws Exception { return (ObjectNode)mapper.readTree(value); }

    @Test void independentOfflineEditsSurviveInBothCopies() throws Exception {
        var base=data("{\"farm\":{\"name\":\"A\"},\"threshold\":25}");
        var cloud=base.deepCopy(); cloud.withObjectProperty("farm").put("name","B");
        var local=base.deepCopy().put("threshold",28);
        var result=FarmSettingsMerge.merge(base,cloud,local);
        assertThat(result.local().at("/farm/name").asText()).isEqualTo("B");
        assertThat(result.cloud().get("threshold").asInt()).isEqualTo(28);
        assertThat(result.agreed()).isEqualTo(result.local()).isEqualTo(result.cloud());
        assertThat(result.conflicts().isEmpty()).isTrue();
    }

    @Test void conflictingValuesRemainVisibleUntilTheOwnerChooses() throws Exception {
        var base=data("{\"threshold\":25}");
        var local=base.deepCopy().put("threshold",26);
        var cloud=base.deepCopy().put("threshold",27);
        var result=FarmSettingsMerge.merge(base,cloud,local);
        assertThat(result.local()).isEqualTo(local);
        assertThat(result.cloud()).isEqualTo(cloud);
        assertThat(result.agreed()).isEqualTo(base);
        assertThat(result.conflicts().get("/threshold")).isEqualTo(data("{\"local\":26,\"cloud\":27}"));
        assertThat(FarmSettingsMerge.merge(result.agreed(),result.cloud(),result.local())).isEqualTo(result);
    }

    @Test void deletedSettingAndExplicitNullAreDifferent() throws Exception {
        var base=data("{\"a/b\":1}");
        var local=mapper.createObjectNode();
        var cloud=base.deepCopy().putNull("a/b");
        var result=FarmSettingsMerge.merge(base,cloud,local);
        assertThat(result.conflicts().get("/a~1b")).isEqualTo(data("{\"cloud\":null}"));
        assertThat(result.local().has("a/b")).isFalse();
    }
}
