package xyz.jasenon.lab.base.service.impl;

import xyz.jasenon.lab.common.error.ErrorCode;
import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import xyz.jasenon.lab.auth.annotation.ActionAuthorized;
import xyz.jasenon.lab.auth.command.UserAuthorizationCommand;
import xyz.jasenon.lab.auth.permission.Permission;
import xyz.jasenon.lab.auth.permission.RelationShip;
import xyz.jasenon.lab.auth.service.Auth;
import xyz.jasenon.lab.auth.service.LaboratoryAuthorization;
import xyz.jasenon.lab.auth.context.UserContext;
import xyz.jasenon.lab.auth.context.UserContextHolder;
import xyz.jasenon.lab.auth.context.UserContextStore;
import xyz.jasenon.lab.auth.exception.AuthenticationRequiredException;
import xyz.jasenon.lab.audit.api.annotation.Audited;
import xyz.jasenon.lab.base.api.dto.ContactUserCreate;
import xyz.jasenon.lab.base.api.dto.UserCreate;
import xyz.jasenon.lab.base.api.dto.UserAuthorizationUpdate;
import xyz.jasenon.lab.base.api.dto.UserListQuery;
import xyz.jasenon.lab.base.api.dto.UserPermissionQuery;
import xyz.jasenon.lab.base.api.dto.UserDelete;
import xyz.jasenon.lab.base.mapper.UserMapper;
import xyz.jasenon.lab.base.mapper.LaboratoryMapper;
import xyz.jasenon.lab.base.context.UserContextFactory;
import xyz.jasenon.lab.base.api.service.UserService;
import xyz.jasenon.lab.common.exception.BusinessException;
import xyz.jasenon.lab.common.rpc.RpcResult;
import xyz.jasenon.lab.base.api.validation.ValidationErrors;
import xyz.jasenon.lab.base.api.model.User;
import xyz.jasenon.lab.observability.annotation.Traced;

import java.util.Set;
import java.util.List;

@DubboService
@Traced("user-service")
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements UserService {


    private final Auth auth;
    private final LaboratoryAuthorization laboratoryAuthorization;
    private final LaboratoryMapper laboratoryMapper;
    private final UserContextStore userContextStore;

    public UserServiceImpl(Auth auth,
                           LaboratoryAuthorization laboratoryAuthorization,
                           LaboratoryMapper laboratoryMapper,
                           UserContextStore userContextStore) {
        this.auth = auth;
        this.laboratoryAuthorization = laboratoryAuthorization;
        this.laboratoryMapper = laboratoryMapper;
        this.userContextStore = userContextStore;
    }

    @Override
    public RpcResult<Boolean> existsByName(String name) {
        return RpcResult.success(nameExists(name));
    }

    @Override
    @Traced(value = "user-service.authenticate", recordArgs = false)
    public RpcResult<User> authenticate(String username, String pwd) {
        User user = this.baseMapper.getUserByUsername(username);
        if (user == null){
            throw new BusinessException(ErrorCode.USER_NOT_FOUND, "用户不存在!");
        }

        if (user.getPassword() == null || user.getPassword().isEmpty()){
            throw new BusinessException(ErrorCode.USER_DISABLED, "该用户不允许使用系统，请联系管理员!");
        }

        if (!BCrypt.checkpw(pwd,user.getPassword())){
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS, "密码错误!");
        }
        userContextStore.save(buildUserContext(user));
        return RpcResult.success(user.mask());
    }

    @Override
    @Traced("user-service.current")
    public RpcResult<User> current() {
        UserContext context = requireUserContext();
        User user = getById(context.getUserId());
        if (user == null) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND, "用户不存在");
        }
        return RpcResult.success(user.mask());
    }

    @Override
    @ActionAuthorized
    @Traced("user-service.list")
    public RpcResult<List<User>> list(UserListQuery query) {
        String keyword = query == null || query.keyword() == null
                ? ""
                : query.keyword().trim();
        return RpcResult.success(baseMapper.listUsers(keyword)
                .stream()
                .map(User::mask)
                .toList());
    }

    @Override
    @ActionAuthorized
    @Traced("user-service.permissions")
    public RpcResult<List<String>> listPermissions(UserPermissionQuery query) {
        if (query == null || isBlank(query.userId())) {
            throw new BusinessException(ErrorCode.USER_ID_REQUIRED);
        }
        return RpcResult.success(auth.list(query.userId().trim()).stream()
                .map(Permission::str)
                .toList());
    }

    @Override
    @ActionAuthorized
    @Traced("user-service.laboratory-scopes")
    public RpcResult<List<String>> listLaboratoryScopes(UserPermissionQuery query) {
        if (query == null || isBlank(query.userId())) {
            throw new BusinessException(ErrorCode.USER_ID_REQUIRED);
        }
        return RpcResult.success(laboratoryAuthorization.directlyGrantedLaboratoryIds(query.userId().trim())
                .stream().sorted().toList());
    }

    @Override
    @Traced(value = "user-service.logout", recordArgs = false)
    public RpcResult<Void> logout() {
        UserContext context = requireUserContext();
        userContextStore.delete(context.getUserId());
        return RpcResult.success();
    }

    private UserContext requireUserContext() {
        UserContext context = UserContextHolder.get();
        if (context == null || context.getUserId() == null || context.getUserId().isBlank()) {
            throw new AuthenticationRequiredException("登陆已过期");
        }
        return context;
    }

    @Override
    @ActionAuthorized
    @Audited("user.create")
    @Transactional
    public RpcResult<User> registerNormalUser(UserCreate command) {
        User normalUser = User.builder()
                .name(command.name())
                .username(command.username())
                .password(command.password())
                .phone(command.phone())
                .email(command.email())
                .mark(command.mark())
                .build();
        ValidationErrors errors = normalUser.validateNormalUser();
        if (errors.hasErrors()) {
            String errorStr = String.join(",", errors.errors());
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, errorStr);
        }

        synchronized (normalUser.getName().intern()){
            boolean exsist = nameExists(normalUser.getName());
            if (exsist) {
                throw new BusinessException(ErrorCode.USER_NAME_CONFLICT, "该姓名已被使用");
            }
            if (!save(normalUser)) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR, "插入失败");
            }
        }
        synchronizeAuthorization(
                normalUser.getId(), command.appRelations(), command.laboratoryIds()
        );
        return RpcResult.success(normalUser);
    }

    @Override
    @ActionAuthorized
    @Audited("contact.create")
    @Transactional
    public RpcResult<User> registerContactUser(ContactUserCreate command) {
        User contactUser = User.builder()
                .name(command.name())
                .phone(command.phone())
                .email(command.email())
                .mark(command.mark())
                .build();
        ValidationErrors errors = contactUser.validateContactUser();
        if (errors.hasErrors()) {
            String errorStr = String.join(",", errors.errors());
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, errorStr);
        }

        synchronized (contactUser.getName().intern()){
            boolean exsist = nameExists(contactUser.getName());
            if (exsist){
                throw new BusinessException(ErrorCode.USER_NAME_CONFLICT, "该姓名已被使用");
            }
            if (!save(contactUser)) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR, "插入失败");
            }
        }
        return RpcResult.success(contactUser);
    }

    @Override
    @ActionAuthorized
    @Audited("user.update")
    @Transactional
    public RpcResult<User> updateUser(UserAuthorizationUpdate command) {
        User user = command.user();
        if (user == null || user.getId() == null || user.getId().isBlank()) {
            throw new BusinessException(ErrorCode.USER_ID_REQUIRED);
        }
        User existing = getById(user.getId());
        if (existing == null) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND, "用户不存在");
        }
        if (isBlank(existing.getUsername()) && isBlank(existing.getPassword())) {
            throw new BusinessException(ErrorCode.CONTACT_LOGIN_ASSIGNMENT_FORBIDDEN, "联系人不能通过用户更新接口分配登录信息或权限");
        }
        if (!updateById(user)) {
            throw new BusinessException(ErrorCode.USER_NOT_FOUND, "用户不存在");
        }
        synchronizeAuthorization(user.getId(), command.appRelations(), command.laboratoryIds());
        User updated = getById(user.getId());
        afterCommit(() -> userContextStore.save(buildUserContext(updated)));
        return RpcResult.success(user);
    }

    @Override
    @ActionAuthorized
    @Audited("user.delete")
    @Transactional
    public RpcResult<Void> deleteUser(UserDelete command) {
        if (command == null || isBlank(command.userId())) {
            throw new BusinessException(ErrorCode.USER_ID_REQUIRED);
        }
        String userId = command.userId().trim();
        UserContext context = requireUserContext();
        if (userId.equals(context.getUserId())) {
            throw new BusinessException(ErrorCode.SELF_DELETION_FORBIDDEN, "不能删除当前登录用户");
        }
        User target = getById(userId);
        if (target == null) {
            throw new BusinessException(ErrorCode.CONTACT_NOT_FOUND, "用户或联系人不存在");
        }
        if (!isBlank(target.getUsername()) || !isBlank(target.getPassword())
                || auth.list(userId).stream().anyMatch(permission -> "super_admin".equals(permission.str()))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "系统用户和超级管理员禁止删除");
        }
        if (!removeById(userId)) {
            throw new BusinessException(ErrorCode.CONTACT_NOT_FOUND, "用户或联系人不存在");
        }
        auth.removeUser(userId);
        afterCommit(() -> userContextStore.delete(userId));
        return RpcResult.success();
    }

    private boolean nameExists(String name) {
        return this.baseMapper.isNameExsist(name);
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private void synchronizeAuthorization(String userId,
                                          Set<RelationShip.App> appRelations,
                                          Set<String> laboratoryIds) {
        auth.synchronize(new UserAuthorizationCommand(userId, appRelations, laboratoryIds));
    }

    private UserContext buildUserContext(User user) {
        // 查询 can_view 而不是直接 viewer tuple，确保 super_admin 等 DSL 继承权限也进入 view scope。
        Set<String> laboratoryIds = laboratoryAuthorization.visibleLaboratoryIds(user.getId());
        var laboratories = laboratoryIds.isEmpty()
                ? java.util.List.<xyz.jasenon.lab.base.api.model.Laboratory>of()
                : laboratoryMapper.selectByIds(laboratoryIds);
        // 外部关系与数据库短暂不一致时，不把已不存在的实验室写入用户可见范围。
        return UserContextFactory.from(user, laboratories);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }


}
