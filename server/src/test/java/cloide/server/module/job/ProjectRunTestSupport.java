package cloide.server.module.job;

import cloide.server.module.project.service.ProjectAccess;
import cloide.server.module.repository.SourceBaselineService;
import java.time.Clock;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** 测试专用：让其他包的跨模块测试装配作业服务，而不放宽生产代码里包内可见的存储与唤醒类型。 */
public final class ProjectRunTestSupport {
    private ProjectRunTestSupport() {
    }

    public static ProjectRunService service(JdbcTemplate jdbc, ProjectAccess access, SourceBaselineService baselines,
            Clock clock) {
        return new ProjectRunService(new ProjectRunStore(jdbc), access, baselines, clock,
                new DefaultListableBeanFactory().getBeanProvider(RunWakeupEvents.class));
    }
}
