package com.crmji.shared;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
public class EntityRegistry {
    private final Map<String, EntityDef> byResource;
    public EntityRegistry(List<EntityDef> defs) { byResource = defs.stream().collect(Collectors.toMap(d -> d.resource, Function.identity())); }
    public EntityDef require(String resource) {
        EntityDef d = byResource.get(resource);
        if (d == null) throw ApiException.notFound("Resource");
        return d;
    }
}

