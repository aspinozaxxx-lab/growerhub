package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.TreeSet;

public final class FarmSettingsMerge {
    private FarmSettingsMerge() {}

    public record Result(ObjectNode cloud, ObjectNode local, ObjectNode agreed, ObjectNode conflicts) {}
    private record Values(JsonNode cloud, JsonNode local, JsonNode agreed) {}

    public static Result merge(ObjectNode base, ObjectNode cloud, ObjectNode local) {
        var conflicts=JsonNodeFactory.instance.objectNode();
        var result=visit("",base,cloud,local,conflicts);
        return new Result((ObjectNode)result.cloud,(ObjectNode)result.local,(ObjectNode)result.agreed,conflicts);
    }

    private static Values visit(String path,JsonNode base,JsonNode cloud,JsonNode local,ObjectNode conflicts) {
        if (cloud.equals(local)) return new Values(cloud,local,local);
        if (cloud.equals(base)) return new Values(local,local,local);
        if (local.equals(base)) return new Values(cloud,cloud,cloud);
        boolean binding=path.startsWith("/slots/") && path.chars().filter(c->c=='/').count()==3;
        if (!binding && cloud.isObject() && local.isObject() && (base.isObject() || base.isMissingNode())) {
            var keys=new TreeSet<String>();
            base.fieldNames().forEachRemaining(keys::add);
            cloud.fieldNames().forEachRemaining(keys::add);
            local.fieldNames().forEachRemaining(keys::add);
            var c=JsonNodeFactory.instance.objectNode();
            var l=c.deepCopy();
            var b=c.deepCopy();
            for (var key:keys) {
                var child=visit(path+"/"+key.replace("~","~0").replace("/","~1"),base.path(key),cloud.path(key),local.path(key),conflicts);
                if (!child.cloud.isMissingNode()) c.set(key,child.cloud);
                if (!child.local.isMissingNode()) l.set(key,child.local);
                if (!child.agreed.isMissingNode()) b.set(key,child.agreed);
            }
            return new Values(c,l,b);
        }
        var conflict=conflicts.putObject(path);
        if (!local.isMissingNode()) conflict.set("local",local);
        if (!cloud.isMissingNode()) conflict.set("cloud",cloud);
        return new Values(cloud,local,base);
    }
}
