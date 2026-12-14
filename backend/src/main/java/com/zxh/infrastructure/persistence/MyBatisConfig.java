package com.zxh.infrastructure.persistence;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.zxh.infrastructure.persistence")
public class MyBatisConfig {
}
