package com.zxh.domain.port;

import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.ParsedDocument;

import java.io.InputStream;

public interface ParserPort {

    ParsedDocument extract(MaterialFileType fileType, InputStream content);
}
