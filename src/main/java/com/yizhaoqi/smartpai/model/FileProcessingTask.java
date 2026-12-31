package com.yizhaoqi.smartpai.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 文件处理任务类，用于Kafka消息传递
 */
@Data
@NoArgsConstructor
public class FileProcessingTask {
    private String fileMd5; // 文件的 MD5 校验值
    @lombok.ToString.Exclude
    private String filePath; // 可能包含预签名 URL，不写入消息日志
    private String fileName; // 文件名
    private String userId;   // 上传用户ID
    private String orgTag;   // 文件所属组织标签
    private boolean isPublic; // 文件是否公开
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String traceId;

    public FileProcessingTask(String fileMd5, String filePath, String fileName,
                              String userId, String orgTag, boolean isPublic) {
        this(fileMd5, filePath, fileName);
        this.userId = userId;
        this.orgTag = orgTag;
        this.isPublic = isPublic;
    }
    
    /**
     * 向后兼容的构造函数
     */
    public FileProcessingTask(String fileMd5, String filePath, String fileName) {
        this.fileMd5 = fileMd5;
        this.filePath = filePath;
        this.fileName = fileName;
        this.userId = null;
        this.orgTag = "DEFAULT";
        this.isPublic = false;
    }
}
