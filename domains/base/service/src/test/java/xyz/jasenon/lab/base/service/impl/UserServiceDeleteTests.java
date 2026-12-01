package xyz.jasenon.lab.base.service.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import xyz.jasenon.lab.auth.context.UserContext;
import xyz.jasenon.lab.auth.context.UserContextHolder;
import xyz.jasenon.lab.auth.context.UserContextStore;
import xyz.jasenon.lab.auth.service.Auth;
import xyz.jasenon.lab.auth.service.LaboratoryAuthorization;
import xyz.jasenon.lab.base.api.dto.UserDelete;
import xyz.jasenon.lab.base.api.model.User;
import xyz.jasenon.lab.base.mapper.LaboratoryMapper;
import xyz.jasenon.lab.base.mapper.UserMapper;
import xyz.jasenon.lab.common.exception.BusinessException;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserServiceDeleteTests {
    @Test
    void infrastructureFailureAfterDeletionStillRollsBackTransaction() {
        User target = User.builder().name("联系人").build();
        target.setId("contact");
        when(userMapper.selectById("contact")).thenReturn(target);
        when(userMapper.deleteById("contact")).thenReturn(1);
        org.mockito.Mockito.doThrow(new IllegalStateException("authorization offline")).when(auth).removeUser("contact");
        var manager = new RecordingTransactionManager();
        var factory = new org.springframework.aop.framework.ProxyFactory(service);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager,
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        UserServiceImpl proxy = (UserServiceImpl) factory.getProxy();
        assertThrows(IllegalStateException.class, () -> proxy.deleteUser(new UserDelete("contact", null)));
        assertEquals(1, manager.rollbacks);
        assertEquals(0, manager.commits);
        verify(contextStore, never()).delete("contact");
    }

    static class RecordingTransactionManager extends org.springframework.transaction.support.AbstractPlatformTransactionManager {
        int commits;
        int rollbacks;
        protected Object doGetTransaction() { return new Object(); }
        protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) { }
        protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) { commits++; }
        protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) { rollbacks++; }
    }

    private UserMapper userMapper;
    private Auth auth;
    private UserContextStore contextStore;
    private UserServiceImpl service;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        auth = mock(Auth.class);
        contextStore = mock(UserContextStore.class);
        service = new UserServiceImpl(
                auth,
                mock(LaboratoryAuthorization.class),
                mock(LaboratoryMapper.class),
                contextStore
        );
        ReflectionTestUtils.setField(service, "baseMapper", userMapper);
        UserContextHolder.set(UserContext.of(
                "operator", "operator", "Operator", Set.of()
        ));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void deletesTargetAndCleansAuthorizationAndSession() {
        User target = User.builder().name("张三").build();
        target.setId("user-2");
        when(userMapper.selectById("user-2")).thenReturn(target);
        when(userMapper.deleteById("user-2")).thenReturn(1);

        service.deleteUser(new UserDelete(" user-2 ", "张三"));

        verify(auth).removeUser("user-2");
        verify(contextStore).delete("user-2");
    }

    @Test
    void rejectsDeletingCurrentUserBeforeMutation() {
        var result = service.deleteUser(new UserDelete("operator", null));
        assertEquals(400, result.errorOption().orElseThrow().status());
        verify(auth, never()).removeUser("operator");
    }

    @Test
    void rejectsSystemLoginUserBeforeMutation() {
        User target = User.builder().name("系统用户").username("login-user").build();
        target.setId("protected");
        when(userMapper.selectById("protected")).thenReturn(target);
        assertEquals(false, service.deleteUser(new UserDelete("protected", null)).successful());
        verify(userMapper, never()).deleteById("protected");
        verify(auth, never()).removeUser("protected");
    }

    @Test
    void rejectsSuperAdminEvenWithoutLoginFields() {
        User target = User.builder().name("超级管理员").build();
        target.setId("admin");
        when(userMapper.selectById("admin")).thenReturn(target);
        when(auth.list("admin")).thenReturn(java.util.List.of(() -> "super_admin"));
        assertEquals(false, service.deleteUser(new UserDelete("admin", null)).successful());
        verify(userMapper, never()).deleteById("admin");
        verify(auth, never()).removeUser("admin");
    }
}
