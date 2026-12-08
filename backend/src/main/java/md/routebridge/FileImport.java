package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.csv.CSVFormat;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.Principal;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.zip.ZipInputStream;

@RestController
@RequestMapping("/v1/file-imports")
final class FileImport {
    private static final List<String> FIELDS=List.of("source_record_id","delivery_key","delivery_date","address","locality",
        "weight_grams","volume_cm3","window_start","window_end","service_seconds","source_status","operation",
        "cod_minor","currency","contact_name","phone","instructions","weight_kg","required","window_rule",
        "source_revision","source_updated_at","order_number","source_url","package_category","recipient_company","items_json",
        "length_mm","width_mm","height_mm","activity_type","pickup_delivery_key");
    private final Db db;
    private final Imports imports;
    private final Identity identity;
    private final TechnicalBudget budget;
    private final Semaphore parsers=new Semaphore(2);

    FileImport(Db db, Imports imports, Identity identity,TechnicalBudget budget) {
        this.db=db; this.imports=imports; this.identity=identity;this.budget=budget;
        ZipSecureFile.setMaxEntrySize(24L*1024*1024);
        ZipSecureFile.setMaxTextSize(10L*1024*1024);
        ZipSecureFile.setMaxFileCount(1200L);
    }

    private record Row(int line,Map<String,String> values,String error) {}
    private record Sheet(List<String> headers,List<Row> rows,List<String> sheets,String format) {}
    private record ImportInput(Sheet sheet, JsonNode mapping, boolean usesTemplate) {}

    @GetMapping("/templates") Map<String,?> templates(Principal p,HttpServletRequest req) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        return Map.of("items", db.rows("""
            select id,name,format from file_import_templates where tenant_id=? order by lower(name),id
            """, actor.tenant()));
    }

    @PostMapping("/templates") Map<String,?> saveTemplate(Principal p,HttpServletRequest req,@RequestBody JsonNode body) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        String name=Problem.text(body,"name",80);
        String format=Problem.text(body,"format",4);
        if (!Set.of("csv","xlsx").contains(format)) throw Problem.bad("INVALID_FILE_TEMPLATE_FORMAT");
        String delimiter=format.equals("csv")?Problem.text(body,"delimiter",3):null;
        if (delimiter!=null && !Set.of(",",";","tab").contains(delimiter)) throw Problem.bad("INVALID_DELIMITER");
        String sheetName=format.equals("xlsx")?worksheetName(body):null;
        JsonNode mapping=validateMapping(body.path("mapping"));
        if (!mapping.has("source_record_id")) throw Problem.bad("STABLE_ID_REQUIRED");
        UUID id=UUID.randomUUID();
        return db.locked(actor.tenant(),()->{
            var existing=db.rows("select name from file_import_templates where tenant_id=?",actor.tenant());
            if (existing.stream().anyMatch(template->name.equalsIgnoreCase((String)template.get("name"))))
                throw Problem.conflict("FILE_TEMPLATE_NAME_EXISTS");
            if (db.run("""
                insert into file_import_templates(tenant_id,id,name,format,delimiter,sheet_name,mapping)
                values(?,?,?,?,?,?,cast(? as jsonb)) on conflict do nothing
                """,actor.tenant(),id,name,format,delimiter,sheetName,db.write(mapping))==0)
                throw Problem.conflict("FILE_TEMPLATE_NAME_EXISTS");
            db.audit(actor.tenant(),actor.user(),"FILE_IMPORT_TEMPLATE_CREATED",id,Map.of("format",format));
            return Map.of("id",id,"name",name,"format",format);
        });
    }

    private static String worksheetName(JsonNode body) {
        JsonNode field=body.path("sheet_name");
        if (!field.isTextual() || field.textValue().isBlank() || field.textValue().length()>31)
            throw Problem.bad("INVALID_SHEET_NAME");
        return field.textValue();
    }

    @DeleteMapping("/templates/{id}") ResponseEntity<Void> deleteTemplate(Principal p,HttpServletRequest req,@PathVariable UUID id) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        return db.tx(()->{
            if (db.run("delete from file_import_templates where tenant_id=? and id=?",actor.tenant(),id)==0)
                throw Problem.missing("RESOURCE_NOT_FOUND");
            db.audit(actor.tenant(),actor.user(),"FILE_IMPORT_TEMPLATE_DELETED",id,Map.of());
            return ResponseEntity.noContent().build();
        });
    }

    @PostMapping("/preview") Map<String,?> preview(Principal p,HttpServletRequest req,
        @RequestParam MultipartFile file,@RequestParam(defaultValue="") String delimiter,
        @RequestParam(defaultValue="0") int sheet,@RequestParam(defaultValue="{}") String mapping,
        @RequestParam(name="template_id",required=false) UUID templateId,
        @RequestParam(name="extension_origin",defaultValue="") String extensionOrigin,
        @RequestParam(name="source_instance_id",required=false) UUID sourceInstanceId) {
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        URI origin=extensionOrigin.isEmpty()?null:verifyExtensionOrigin(extensionOrigin);
        verifySource(actor.tenant(),sourceInstanceId,origin);
        return withParser(actor.tenant(),()->{
            var input=open(actor.tenant(),file,delimiter,sheet,mapping,templateId);
            Sheet result=input.sheet;
            var samples=result.rows.stream().limit(20).map(row -> {
                var item=normalize(row,input.mapping,input.usesTemplate);
                return Map.of("row",row.line,"source",row.values,"normalized",item,"field_provenance",origins(row,input,item));
            }).toList();
            return Map.of("headers",result.headers,"sheet_names",result.sheets,"format",result.format,
                "total",result.rows.size(),"samples",samples,"fields",FIELDS,"mapping",input.mapping);
        });
    }

    @PostMapping ResponseEntity<?> commit(Principal p,HttpServletRequest req,@RequestHeader("Idempotency-Key") String key,
        @RequestParam MultipartFile file,@RequestParam(defaultValue="") String delimiter,
        @RequestParam(defaultValue="0") int sheet,@RequestParam(defaultValue="{}") String mapping,
        @RequestParam(name="template_id",required=false) UUID templateId,
        @RequestParam(name="extension_origin",defaultValue="") String extensionOrigin,
        @RequestParam(name="source_instance_id",required=false) UUID sourceInstanceId) {
        Jobs.requireKey(key);
        var actor=identity.current(p,req);
        actor.require("OWNER","ADMIN","DISPATCHER");
        URI origin=extensionOrigin.isEmpty()?null:verifyExtensionOrigin(extensionOrigin);
        verifySource(actor.tenant(),sourceInstanceId,origin);
        return withParser(actor.tenant(),()->{
            var input=open(actor.tenant(),file,delimiter,sheet,mapping,templateId);
            var items=db.json.createArrayNode();
            var provenance=db.json.createArrayNode();
            for (var row:input.sheet.rows) {
                var item=normalize(row,input.mapping,input.usesTemplate);
                items.add(item);
                provenance.add(origins(row,input,item));
            }
            UUID job=db.tx(()->{
                UUID connection=sourceInstanceId!=null?sourceInstanceId:origin==null?imports.fileConnection(actor.tenant()):imports.fileConnection(actor.tenant(),
                    "extension:"+origin,"Extensie · "+origin.getAuthority());
                return imports.queue(actor.tenant(),connection,key,items,true,null,provenance);
            });
            return ImportApi.accepted(job,"import-batches");
        });
    }

    private <T> T withParser(UUID tenant,Supplier<T> operation) {
        if (!parsers.tryAcquire()) throw new Problem(429,"FILE_IMPORT_BUSY",Map.of("retry_after",2));
        try {
            budget.consume(tenant,TechnicalBudget.Resource.FILE_PREVIEWS,1);
            return operation.get();
        } finally {
            parsers.release();
        }
    }

    private void verifySource(UUID tenant,UUID source,URI origin) {
        if (source==null) return;
        var settings=db.one("""
            select source_origin from connections where tenant_id=? and id=? and provider='FILE'
              and source_instance_key is not null and status='READY'
            """,tenant,source);
        if (origin!=null && !origin.toString().equals(settings.get("source_origin")))
            throw Problem.bad("SOURCE_ORIGIN_MISMATCH");
    }

    static URI verifyExtensionOrigin(String value) {
        try {
            URI uri=URI.create(value);
            if (value.length()<=250 && Set.of("http","https").contains(uri.getScheme()) && uri.getHost()!=null
                && uri.getRawUserInfo()==null && uri.getPort()<=65535 && uri.getPath().isEmpty() && uri.getRawQuery()==null
                && uri.getRawFragment()==null && value.equals(uri.toString().toLowerCase(Locale.ROOT))) return uri;
        } catch (IllegalArgumentException invalid) {
            throw Problem.bad("INVALID_EXTENSION_ORIGIN");
        }
        throw Problem.bad("INVALID_EXTENSION_ORIGIN");
    }

    private ImportInput open(UUID tenant,MultipartFile file,String delimiter,int sheet,String text,UUID templateId) {
        if (templateId!=null) {
            var template=db.one("select format,delimiter,sheet_name,mapping from file_import_templates where tenant_id=? and id=?",
                tenant,templateId);
            if (!fileFormat(file).equals(template.get("format"))) throw Problem.bad("FILE_TEMPLATE_MISMATCH");
            Sheet parsed=parse(file,Objects.toString(template.get("delimiter"),""),0,(String)template.get("sheet_name"));
            JsonNode mapping=db.read(template.get("mapping"));
            requireColumns(mapping,parsed.headers,"FILE_TEMPLATE_MISMATCH");
            return new ImportInput(parsed,mapping,true);
        }
        if (text.length()>8192) throw Problem.bad("INVALID_MAPPING");
        JsonNode mapping;
        try { mapping=db.json.readTree(text); }
        catch (IOException error) { throw Problem.bad("INVALID_MAPPING"); }
        Sheet parsed=parse(file,delimiter,sheet,null);
        validateMapping(mapping);
        requireColumns(mapping,parsed.headers,"INVALID_MAPPING");
        return new ImportInput(parsed,mapping,false);
    }

    private JsonNode validateMapping(JsonNode mapping) {
        if (mapping==null || !mapping.isObject()) throw Problem.bad("INVALID_MAPPING");
        mapping.fields().forEachRemaining(pair -> {
            if (!FIELDS.contains(pair.getKey()) || !pair.getValue().isTextual() || pair.getValue().asText().isBlank()
                || pair.getValue().asText().length()>100) throw Problem.bad("INVALID_MAPPING");
        });
        return mapping;
    }

    private void requireColumns(JsonNode mapping,List<String> headers,String errorCode) {
        for (JsonNode column:mapping) if (!headers.contains(column.asText())) throw Problem.bad(errorCode);
    }

    private ObjectNode normalize(Row row,JsonNode mapping,boolean explicit) {
        var result=db.json.createObjectNode().put("_row",row.line);
        if (row.error!=null) return result.put("_error",row.error);
        java.util.function.Function<String,String> field=key -> row.values.getOrDefault(mapping.path(key).asText(explicit?"":key),"").strip();
        String id=field.apply("source_record_id");
        String operation=field.apply("operation").isBlank()?"upsert":field.apply("operation");
        result.put("source_record_id",id).put("delivery_key",field.apply("delivery_key").isBlank()?"main":field.apply("delivery_key"))
            .put("operation",operation);
        if (id.isBlank()) return result.put("_error","STABLE_ID_REQUIRED");
        String revision=field.apply("source_revision"),updated=field.apply("source_updated_at");
        if (!revision.isBlank() || !updated.isBlank()) {
            if (revision.isBlank() || updated.isBlank()) return result.put("_error","SOURCE_REVISION_AND_TIME_REQUIRED");
            try {result.put("source_revision",Long.parseLong(revision)).put("source_updated_at",updated);}
            catch (NumberFormatException invalid) {return result.put("_error","INVALID_SOURCE_REVISION");}
        }
        if (operation.equals("cancel")) return result;
        result.put("mode","full_snapshot").put("delivery_date",field.apply("delivery_date"));
        result.put("source_status",field.apply("source_status").isBlank()?"ready_for_delivery":field.apply("source_status"));
        var address=result.putObject("address").put("raw_text",field.apply("address")).put("country_code","MD");
        if (!field.apply("locality").isBlank()) address.put("locality",field.apply("locality"));
        if (!field.apply("window_start").isBlank() || !field.apply("window_end").isBlank())
            result.putObject("window").put("start",field.apply("window_start")).put("end",field.apply("window_end"));
        for (String key:List.of("contact_name","phone","instructions","window_rule","order_number","source_url","package_category",
            "activity_type","pickup_delivery_key")) {
            var value=field.apply(key);
            if (key.equals("phone") && value.startsWith("'+") && value.substring(2).matches("[0-9 ()-]{4,35}"))
                value=value.substring(1);
            if (!value.isBlank()) result.put(key,value);
        }
        String company=field.apply("recipient_company");
        if (!company.isBlank()) result.putObject("recipient").put("company",company);
        String items=field.apply("items_json");
        if (!items.isBlank()) {
            if (items.length()>32_767) return result.put("_error","INVALID_ORDER_ITEMS");
            try {
                var lines=db.json.readTree(items);
                if (!lines.isArray()||lines.size()>200) return result.put("_error","INVALID_ORDER_ITEMS");
                result.set("items",lines);
            } catch (IOException invalid) {return result.put("_error","INVALID_ORDER_ITEMS");}
        }
        try {
            var dimensions=List.of("length","width","height");
            if (dimensions.stream().anyMatch(value->!field.apply(value+"_mm").isBlank())) {
                var output=result.putObject("dimensions_mm");
                for (String value:dimensions) output.put(value,Integer.parseInt(field.apply(value+"_mm")));
            }
            for (String key:List.of("weight_grams","volume_cm3","service_seconds")) {
                if (!field.apply(key).isBlank()) result.put(key,Long.parseLong(field.apply(key)));
            }
            if (!field.apply("weight_kg").isBlank()) {
                if (result.has("weight_grams")) return result.put("_error","AMBIGUOUS_WEIGHT");
                result.put("weight_grams",new BigDecimal(field.apply("weight_kg").replace(',','.')).movePointRight(3)
                    .setScale(0,RoundingMode.UNNECESSARY).longValueExact());
            }
            if (!field.apply("cod_minor").isBlank()) result.putObject("cod")
                .put("amount_minor",Long.parseLong(field.apply("cod_minor"))).put("currency",
                    field.apply("currency").isBlank()?"MDL":field.apply("currency"));
            if (!field.apply("required").isBlank()) {
                if (!Set.of("true","false").contains(field.apply("required"))) return result.put("_error","INVALID_REQUIRED");
                result.put("required",Boolean.parseBoolean(field.apply("required")));
            }
        } catch (IllegalArgumentException | ArithmeticException error) {
            return result.put("_error","INVALID_NUMERIC_COLUMN");
        }
        return result;
    }

    private ObjectNode origins(Row row,ImportInput input,JsonNode item) {
        var fields=db.json.createObjectNode();
        if (item.has("_error") || !"upsert".equals(item.path("operation").asText())) return fields;
        for (String field:FIELDS) {
            String column=input.mapping.path(field).asText(input.usesTemplate?"":field);
            String path=FieldProvenance.path(field);
            if (row.values.getOrDefault(column,"").isBlank() || !FieldProvenance.present(item,path)) continue;
            if (field.equals("weight_kg")) FieldProvenance.mark(fields,path,"COLUMN",column,"kg",1000L);
            else FieldProvenance.mark(fields,path,"COLUMN",column);
            if (field.equals("items_json")) for (String key:FieldProvenance.ITEM_FIELDS) {
                if (FieldProvenance.anyItemHas(item,key)) FieldProvenance.mark(fields,"/items/*/"+key,"COLUMN",column);
            }
        }
        for (String path:List.of("/address/country_code","/source_status","/delivery_key","/cod/currency")) {
            if (FieldProvenance.present(item,path) && !fields.has(path)) FieldProvenance.mark(fields,path,"DEFAULT","");
        }
        FieldProvenance.defaults(fields,item);
        return fields;
    }

    private String fileFormat(MultipartFile file) {
        String name=Objects.toString(file.getOriginalFilename(),"").toLowerCase(Locale.ROOT);
        if (name.endsWith(".xlsx")) return "xlsx";
        if (name.endsWith(".csv")) return "csv";
        throw Problem.bad("UNSUPPORTED_FILE_TYPE");
    }

    private Sheet parse(MultipartFile file,String separator,int sheetIndex,String sheetName) {
        if (file.isEmpty() || file.getSize()>10L*1024*1024) throw Problem.bad("INVALID_FILE_SIZE");
        try {
            byte[] bytes=file.getBytes();
            return fileFormat(file).equals("xlsx")?excel(bytes,sheetIndex,sheetName):csv(bytes,separator);
        } catch (IOException | org.apache.poi.openxml4j.exceptions.OLE2NotOfficeXmlFileException error) {
            throw Problem.bad("INVALID_FILE");
        }
    }

    private Sheet csv(byte[] bytes,String separator) throws IOException {
        String csv=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().replaceFirst("^\uFEFF","");
        char delimiter;
        if (!separator.isBlank()) {
            if (!Set.of(",",";","tab").contains(separator)) throw Problem.bad("INVALID_DELIMITER");
            delimiter=separator.equals("tab")?'\t':separator.charAt(0);
        } else {
            String first=csv.lines().findFirst().orElse("");
            var scores=new TreeMap<Integer,List<Character>>();
            for (char c : new char[]{',',';','\t'}) {
                int count=0; boolean quoted=false;
                for (char a:first.toCharArray()) {
                    if (a=='"') quoted=!quoted;
                    if (a==c && !quoted) count++;
                }
                scores.computeIfAbsent(count,ignored->new ArrayList<>()).add(c);
            }
            if (scores.lastKey()==0 || scores.lastEntry().getValue().size()!=1) throw Problem.bad("DELIMITER_REQUIRED");
            delimiter=scores.lastEntry().getValue().getFirst();
        }
        try (var parser=CSVFormat.DEFAULT.builder().setDelimiter(delimiter).get().parse(new StringReader(csv))) {
            var iterator=parser.iterator();
            if (!iterator.hasNext()) throw Problem.bad("EMPTY_FILE");
            var headers=checkHeaders(iterator.next().toList());
            var rows=new ArrayList<Row>();
            while (iterator.hasNext()) {
                var record=iterator.next();
                if (rows.size()>=10_000) throw Problem.bad("FILE_ROW_LIMIT");
                var values=new LinkedHashMap<String,String>();
                boolean valid=record.size()==headers.size();
                if (valid) for (int i=0;i<headers.size();i++) values.put(headers.get(i),record.get(i));
                rows.add(new Row(Math.toIntExact(record.getRecordNumber()),values,valid?null:"COLUMN_COUNT_MISMATCH"));
            }
            return new Sheet(headers,rows,List.of(),delimiter=='\t'?"tab":Character.toString(delimiter));
        } catch (UncheckedIOException error) { throw Problem.bad("INVALID_CSV"); }
    }

    private Sheet excel(byte[] bytes,int index,String sheetName) throws IOException {
        try (var zip=new ZipInputStream(new ByteArrayInputStream(bytes))) {
            int entries=0;
            long expanded=0;
            var chunk=new byte[8192];
            for (var entry=zip.getNextEntry(); entry!=null; entry=zip.getNextEntry()) {
                if (++entries>1200) throw Problem.bad("XLSX_EXPANSION_LIMIT");
                String path=entry.getName().toLowerCase(Locale.ROOT);
                if (path.contains("vba") || path.startsWith("xl/externallinks") || path.startsWith("xl/embeddings"))
                    throw Problem.bad("UNSUPPORTED_WORKBOOK_CONTENT");
                for (int read=zip.read(chunk);read!=-1;read=zip.read(chunk)) {
                    expanded+=read;
                    if (expanded>40L*1024*1024) throw Problem.bad("XLSX_EXPANSION_LIMIT");
                }
            }
        }
        try (var book=new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            if (book.getNumberOfSheets()>20) throw Problem.bad("INVALID_SHEET");
            var names=new ArrayList<String>();
            for (int i=0;i<book.getNumberOfSheets();i++) names.add(book.getSheetName(i));
            if (sheetName!=null) {
                index=names.indexOf(sheetName);
                if (index<0) throw Problem.bad("FILE_TEMPLATE_MISMATCH");
            }
            if (index<0 || index>=names.size()) throw Problem.bad("INVALID_SHEET");
            var sheet=book.getSheetAt(index);
            var first=sheet.getRow(0);
            if (first==null || first.getLastCellNum()>100) throw Problem.bad("INVALID_HEADERS");
            var display=new DataFormatter(Locale.ROOT);
            var raw=new ArrayList<String>();
            for (int i=0;i<first.getLastCellNum();i++) raw.add(cell(first.getCell(i),display));
            var headers=checkHeaders(raw);
            if (sheet.getLastRowNum()>10_000) throw Problem.bad("FILE_ROW_LIMIT");
            var rows=new ArrayList<Row>();
            for (int n=1;n<=sheet.getLastRowNum();n++) {
                var record=sheet.getRow(n);
                if (record==null) continue;
                var values=new LinkedHashMap<String,String>();
                String error=null;
                for (int i=0;i<headers.size();i++) {
                    try { values.put(headers.get(i),cell(record.getCell(i),display)); }
                    catch (Problem problem) { error=problem.getMessage()+":"+headers.get(i); }
                }
                if (error!=null || values.values().stream().anyMatch(value->!value.isBlank()))
                    rows.add(new Row(n+1,values,error));
            }
            return new Sheet(headers,rows,names,"xlsx");
        } catch (org.apache.poi.ooxml.POIXMLException error) { throw Problem.bad("INVALID_XLSX"); }
    }

    private String cell(Cell cell,DataFormatter format) {
        if (cell==null) return "";
        if (cell.getCellType()==CellType.FORMULA) throw Problem.bad("FORMULA_UNSUPPORTED");
        if (cell.getCellType()==CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
            if (cell.getNumericCellValue()<1) return cell.getLocalDateTimeCellValue().toLocalTime().toString();
            return cell.getLocalDateTimeCellValue().toLocalDate().toString();
        }
        return format.formatCellValue(cell);
    }

    private List<String> checkHeaders(List<String> original) {
        var headers=original.stream().map(String::strip).toList();
        if (headers.isEmpty() || headers.size()>100 || headers.stream().anyMatch(h->h.isBlank() || h.length()>100)
            || new HashSet<>(headers).size()!=headers.size()) throw Problem.bad("INVALID_HEADERS");
        return headers;
    }
}
