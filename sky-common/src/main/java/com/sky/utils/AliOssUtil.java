package com.sky.utils;

import com.aliyun.oss.ClientException;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.OSSException;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;

@Data
@AllArgsConstructor
@Slf4j
public class AliOssUtil {

    private String endpoint;
    private String accessKeyId;
    private String accessKeySecret;
    private String bucketName;

    /**
     * 文件上传
     *
     * @param bytes      文件字节数组
     * @param objectName OSS 对象名称
     * @return 文件访问路径
     */
    public String upload(byte[] bytes, String objectName) {
        // 创建OSSClient实例
        OSS ossClient = new OSSClientBuilder().build(endpoint, accessKeyId, accessKeySecret);

        try {
            // 创建PutObject请求
            ossClient.putObject(bucketName, objectName, new ByteArrayInputStream(bytes));
        } catch (OSSException oe) {
            log.error("OSS上传失败，错误码：{}，错误信息：{}，RequestId：{}",
                    oe.getErrorCode(), oe.getErrorMessage(), oe.getRequestId(), oe);
            throw new RuntimeException("OSS文件上传失败：" + oe.getErrorMessage(), oe);
        } catch (ClientException ce) {
            log.error("OSS客户端连接失败：{}", ce.getMessage(), ce);
            throw new RuntimeException("OSS客户端连接失败", ce);
        } finally {
            ossClient.shutdown();
        }

        // 文件访问路径规则 https://BucketName.Endpoint/ObjectName
        String fileUrl = "https://" + bucketName + "." + endpoint + "/" + objectName;
        log.info("文件上传到:{}", fileUrl);
        return fileUrl;
    }
}