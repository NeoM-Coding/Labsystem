package xyz.jasenon.lab.auth.client;

import co.permify.sdk.api.DataApi;
import co.permify.sdk.api.PermissionApi;
import co.permify.sdk.api.SchemaApi;
import co.permify.sdk.client.ApiClient;
import co.permify.sdk.client.ApiException;
import co.permify.sdk.model.*;
import lombok.extern.slf4j.Slf4j;
import xyz.jasenon.lab.auth.SourceType;
import xyz.jasenon.lab.auth.config.PermifyAuthProperties;
import xyz.jasenon.lab.auth.permission.Permission;
import xyz.jasenon.lab.auth.permission.RelationShip;

import xyz.jasenon.lab.common.error.ErrorCode;
import xyz.jasenon.lab.common.exception.BusinessException;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;

@Slf4j
public class AuthClient implements AuthorizationOperations {

    private static BusinessException dependencyFailure(String operation, ApiException cause) {
        ErrorCode code = ErrorCode.AUTH_DEPENDENCY_FAILED;
        BusinessException error = new BusinessException(code, operation + "，请稍后重试");
        error.initCause(cause);
        return error;
    }

    private final ApiClient client;
    private final String dependencyAddress;
    private final String tenantId;
    private final int depth;
    private final long lookupPageSize;
    private volatile String schemaVersion;

    public AuthClient(PermifyAuthProperties properties) {
        ApiClient client = new ApiClient();
        client.updateBaseUri(properties.getBaseUrl());
        this.client = client;
        var uri = java.net.URI.create(properties.getBaseUrl());
        this.dependencyAddress = uri.getScheme() + "://" + uri.getHost()
                + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        this.tenantId = properties.getTenantId();
        this.depth = properties.getDepth();
        this.lookupPageSize = properties.getLookupPageSize();
        this.schemaVersion = normalize(properties.getSchemaVersion());
        log.info("AuthClient 初始化完毕 url:{} tenant:{}", properties.getBaseUrl(), tenantId);
    }

    public synchronized void updateSchemaVersion() {
        xyz.jasenon.lab.observability.context.Tracing.operation("permify.schema.list")
                .attribute("server.address", dependencyAddress)
                .attribute("auth.tenant", tenantId)
                .run(this::loadSchemaVersion);
    }

    private void loadSchemaVersion() {
        SchemaApi api = new SchemaApi(client);
        var body = new SchemaListBody()
                .pageSize(100L)
                .continuousToken("");
        try {
            var resp = api.schemasList(tenantId, body);
            if (resp.getSchemas() != null &&  !resp.getSchemas().isEmpty()){
                schemaVersion = resp.getSchemas().get(0).getVersion();
                return;
            }
            throw new IllegalStateException("Permify 中尚未上传授权模型");
        } catch (ApiException e) {
            log.error("auth_dependency_failure operation=schema.list endpoint={} tenant={} http_status={}",
                    dependencyAddress, tenantId, e.getCode(), e);
            throw dependencyFailure("授权服务不可用，无法同步权限模型版本", e);
        }
    }

    @Override
    public boolean grant(SourceType source, String sourceId, RelationShip relationShip, SourceType target, String targetId){
        DataApi api = new DataApi(client);
        var body = new WriteRelationshipsBody()
                .metadata(new RelationshipWriteRequestMetadata().schemaVersion(requireSchemaVersion()))
                .tuples(List.of(AuthClient.tuple(source,sourceId,relationShip,target,targetId)));
        try {
            var resp = api.relationshipsWrite(tenantId,body);
            return true;
        }catch (ApiException e){
            log.error("ApiException:{}",e.getMessage());
            log.error("grant relationship error args:{} {} {} {} {}",
                    source, sourceId, relationShip, target, targetId
            );
            throw dependencyFailure("授权失败", e);
        }
    }

    @Override
    public boolean revoke(SourceType source, String sourceId, RelationShip relationShip, SourceType target, String targetId){
        DataApi api = new DataApi(client);
        var body = new DeleteRelationshipsBody()
                .filter(filter(source,sourceId,relationShip,target,targetId));
        try {
            var resp = api.relationshipsDelete(tenantId, body);
            return true;
        }catch (ApiException e){
            log.error("ApiException:{}",e.getMessage());
            log.error("revoke relationship error args:{} {} {} {} {}",
                    source, sourceId, relationShip, target, targetId
            );
            throw dependencyFailure("回收权限失败", e);
        }
    }

    @Override
    public boolean deleteEntityData(SourceType source, String sourceId) {
        DataApi api = new DataApi(client);
        var body = dataDeleteBody(source, sourceId);
        try {
            api.dataDelete(tenantId, body);
            return true;
        } catch (ApiException e) {
            log.error("delete entity data error args:{} {}", source, sourceId, e);
            throw dependencyFailure("清理资源授权数据失败", e);
        }
    }

    static DataDeleteBody dataDeleteBody(SourceType source, String sourceId) {
        EntityFilter entityFilter = new EntityFilter()
                .type(source.name())
                .ids(List.of(sourceId));
        // Permify requires both embedded filters even when the entity has no attributes.
        return new DataDeleteBody()
                .tupleFilter(new TupleFilter().entity(entityFilter))
                .attributeFilter(new AttributeFilter().entity(entityFilter));
    }

    @Override
    public boolean check(SourceType source, String sourceId, Permission permission, SourceType target, String targetId){
        PermissionApi api = new PermissionApi(client);
        var body = new CheckBody()
                .entity(entity(source,sourceId))
                .subject(subject(target,targetId))
                .permission(permission.str())
                .metadata(new PermissionCheckRequestMetadata()
                        .schemaVersion(requireSchemaVersion())
                        .depth(depth)
                );
        try {
            var resp = api.permissionsCheck(tenantId, body);
            return resp.getCan() == CheckResult.ALLOWED;
        }catch (ApiException e){
            log.error("ApiException:{}",e.getMessage());
            log.error("check permission error args:{} {} {} {} {}",
                    source, sourceId, permission, target, targetId
            );
            throw dependencyFailure("验证权限失败", e);
        }
    }

    @Override
    public Set<String> relationsOf(SourceType source, String sourceId, SourceType target, String targetId) {
        DataApi api = new DataApi(client);
        Set<String> relations = new LinkedHashSet<>();
        String continuousToken = "";
        try {
            do {
                var body = relationshipReadBody(new TupleFilter()
                                .entity(new EntityFilter().type(source.name()).ids(List.of(sourceId)))
                                .subject(new SubjectFilter().type(target.name()).ids(List.of(targetId))),
                        continuousToken);
                var response = api.dataRelationshipsRead(tenantId, body);
                if (response.getTuples() != null) {
                    response.getTuples().stream()
                            .map(Tuple::getRelation)
                            .filter(AuthClient::hasText)
                            .forEach(relations::add);
                }
                continuousToken = normalize(response.getContinuousToken());
            } while (!continuousToken.isEmpty());
            return Set.copyOf(relations);
        } catch (ApiException e) {
            log.error("read relationships error args:{} {} {} {}", source, sourceId, target, targetId, e);
            throw dependencyFailure("查询用户关系失败", e);
        }
    }

    @Override
    public Set<String> entityIdsOf(SourceType source, RelationShip relationShip,
                                   SourceType target, String targetId) {
        DataApi api = new DataApi(client);
        Set<String> entityIds = new LinkedHashSet<>();
        String continuousToken = "";
        try {
            do {
                var body = relationshipReadBody(new TupleFilter()
                                .entity(new EntityFilter().type(source.name()))
                                .relation(relationShip.str())
                                .subject(new SubjectFilter().type(target.name()).ids(List.of(targetId))),
                        continuousToken);
                var response = api.dataRelationshipsRead(tenantId, body);
                if (response.getTuples() != null) {
                    response.getTuples().stream()
                            .map(Tuple::getEntity)
                            .filter(java.util.Objects::nonNull)
                            .map(Entity::getId)
                            .filter(AuthClient::hasText)
                            .forEach(entityIds::add);
                }
                continuousToken = normalize(response.getContinuousToken());
            } while (!continuousToken.isEmpty());
            return Set.copyOf(entityIds);
        } catch (ApiException e) {
            log.error("read relationship entities error args:{} {} {} {}",
                    source, relationShip, target, targetId, e);
            throw dependencyFailure("查询用户资源关系失败", e);
        }
    }

    @Override
    public Set<String> subjectIdsOf(SourceType source, String sourceId,
                                    RelationShip relationShip, SourceType target) {
        DataApi api = new DataApi(client);
        Set<String> subjectIds = new LinkedHashSet<>();
        String continuousToken = "";
        try {
            do {
                var body = relationshipReadBody(new TupleFilter()
                                .entity(new EntityFilter().type(source.name()).ids(List.of(sourceId)))
                                .relation(relationShip.str())
                                .subject(new SubjectFilter().type(target.name())),
                        continuousToken);
                var response = api.dataRelationshipsRead(tenantId, body);
                if (response.getTuples() != null) {
                    response.getTuples().stream()
                            .map(Tuple::getSubject)
                            .filter(java.util.Objects::nonNull)
                            .map(Subject::getId)
                            .filter(AuthClient::hasText)
                            .forEach(subjectIds::add);
                }
                continuousToken = normalize(response.getContinuousToken());
            } while (!continuousToken.isEmpty());
            return Set.copyOf(subjectIds);
        } catch (ApiException e) {
            log.error("read relationship subjects error args:{} {} {} {}",
                    source, sourceId, relationShip, target, e);
            throw dependencyFailure("查询资源用户关系失败", e);
        }
    }

    static ReadRelationshipsBody relationshipReadBody(TupleFilter filter, String continuousToken) {
        return new ReadRelationshipsBody()
                .metadata(new RelationshipReadRequestMetadata().snapToken(""))
                .filter(filter)
                .pageSize(100L)
                .continuousToken(continuousToken);
    }

    @Override
    public Set<String> lookupEntityIds(SourceType entityType, Permission permission,
                                       SourceType subjectType, String subjectId) {
        // Permission lookup 会展开 DSL 中的继承路径，例如 super_admin -> laboratory.can_view。
        PermissionApi api = new PermissionApi(client);
        Set<String> entityIds = new LinkedHashSet<>();
        String continuousToken = "";
        try {
            do {
                // Permify 使用 continuous token 分页，必须遍历到空 token 才是完整 view scope。
                var body = new LookupEntityBody()
                        .metadata(new PermissionLookupEntityRequestMetadata()
                                .schemaVersion(requireSchemaVersion())
                                .depth(depth))
                        .entityType(entityType.name())
                        .permission(permission.str())
                        .subject(subject(subjectType, subjectId))
                        .pageSize(lookupPageSize)
                        .continuousToken(continuousToken);
                var response = api.permissionsLookupEntity(tenantId, body);
                if (response.getEntityIds() != null) {
                    response.getEntityIds().stream()
                            .filter(AuthClient::hasText)
                            .forEach(entityIds::add);
                }
                continuousToken = normalize(response.getContinuousToken());
            } while (!continuousToken.isEmpty());
            return Set.copyOf(entityIds);
        } catch (ApiException e) {
            log.error("lookup permission entities error args:{} {} {} {}",
                    entityType, permission, subjectType, subjectId, e);
            throw dependencyFailure("反向查询用户可访问资源失败", e);
        }
    }

    @Override
    public Set<String> lookupSubjectIds(SourceType entityType, String entityId,
                                        Permission permission, SourceType subjectType) {
        // LookupSubject 会展开 permission 表达式，结果包含间接获得权限的用户。
        PermissionApi api = new PermissionApi(client);
        Set<String> subjectIds = new LinkedHashSet<>();
        String continuousToken = "";
        try {
            do {
                var body = new LookupSubjectBody()
                        .metadata(new PermissionLookupSubjectRequestMetadata()
                                .schemaVersion(requireSchemaVersion())
                                .depth(depth))
                        .entity(entity(entityType, entityId))
                        .permission(permission.str())
                        .subjectReference(new RelationReference().type(subjectType.name()))
                        .pageSize(lookupPageSize)
                        .continuousToken(continuousToken);
                var response = api.permissionsLookupSubject(tenantId, body);
                if (response.getSubjectIds() != null) {
                    response.getSubjectIds().stream()
                            .filter(AuthClient::hasText)
                            .forEach(subjectIds::add);
                }
                continuousToken = normalize(response.getContinuousToken());
            } while (!continuousToken.isEmpty());
            return Set.copyOf(subjectIds);
        } catch (ApiException e) {
            log.error("lookup permission subjects error args:{} {} {} {}",
                    entityType, entityId, permission, subjectType, e);
            throw dependencyFailure("反向查询资源可访问用户失败", e);
        }
    }

    private static Tuple tuple(SourceType source, String sourceId, RelationShip relationShip, SourceType target, String targetId){
        Entity entity = new Entity().type(source.name()).id(sourceId);
        Subject subject = new Subject().type(target.name()).id(targetId);
        return new Tuple().entity(entity).relation(relationShip.str()).subject(subject);
    }

    private static TupleFilter filter(SourceType source, String sourceId, RelationShip relationShip, SourceType target, String targetId){
        EntityFilter eFilter = new EntityFilter().type(source.name()).ids(List.of(sourceId));
        SubjectFilter sFilter = new SubjectFilter().type(target.name()).ids(List.of(targetId));
        return new TupleFilter().entity(eFilter).relation(relationShip.str()).subject(sFilter);
    }

    private static Entity entity(SourceType source, String sourceId){
        return new Entity().type(source.name()).id(sourceId);
    }

    private static Subject subject(SourceType target, String targetId){
        return new Subject().type(target.name()).id(targetId);
    }

    private String requireSchemaVersion() {
        if (schemaVersion.isEmpty()) {
            updateSchemaVersion();
        }
        return schemaVersion;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

}
