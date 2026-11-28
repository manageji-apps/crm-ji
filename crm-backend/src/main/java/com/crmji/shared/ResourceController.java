package com.crmji.shared;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * One controller serves list / get / create / patch / delete for every declared EntityDef under /api/v1/{resource}.
 * More specific controllers (workflow actions, users, pipelines ...) take precedence over these generic mappings.
 */
@RestController
@RequestMapping("/api/v1")
class ResourceController {
    private final EntityRegistry registry;
    private final CrudService crud;
    ResourceController(EntityRegistry registry, CrudService crud) { this.registry = registry; this.crud = crud; }

    @GetMapping("/{resource}")
    Map<String, Object> list(@PathVariable String resource, @RequestParam Map<String, String> q) { return crud.list(registry.require(resource), q); }

    @GetMapping("/{resource}/{id}")
    Map<String, Object> get(@PathVariable String resource, @PathVariable UUID id) { return crud.get(registry.require(resource), id); }

    @PostMapping("/{resource}")
    ResponseEntity<Map<String, Object>> create(@PathVariable String resource, @RequestBody Map<String, Object> body) {
        return ResponseEntity.status(201).body(crud.create(registry.require(resource), body));
    }

    @PatchMapping("/{resource}/{id}")
    Map<String, Object> update(@PathVariable String resource, @PathVariable UUID id, @RequestBody Map<String, Object> body) {
        return crud.update(registry.require(resource), id, body);
    }

    @DeleteMapping("/{resource}/{id}")
    ResponseEntity<Void> delete(@PathVariable String resource, @PathVariable UUID id) {
        crud.delete(registry.require(resource), id);
        return ResponseEntity.noContent().build();
    }
}
