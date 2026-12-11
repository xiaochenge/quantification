package com.quantification.astock.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 行业映射表 {@code astock_industry} 的数据访问。
 *
 * <p>整表很小（约 5000 行），所以提供"一次全读"的方法，调用方在内存里查，
 * 避免每只股票一次 SQL。
 */
@Mapper
public interface AstockIndustryMapper {

    /** 单条行业映射（批量 upsert 用）。 */
    record IndustryRow(String stockCode, String industry, LocalDate reportDate) {
    }

    /**
     * 批量写入/更新行业映射。
     *
     * @param rows 行业行
     * @return 影响行数
     */
    @Insert("""
            <script>
            INSERT INTO astock_industry (stock_code, industry, report_date)
            VALUES
            <foreach collection="rows" item="r" separator=",">
                (#{r.stockCode}, #{r.industry}, #{r.reportDate})
            </foreach>
            ON DUPLICATE KEY UPDATE
                industry = VALUES(industry),
                report_date = VALUES(report_date)
            </script>
            """)
    int upsertBatch(@Param("rows") List<IndustryRow> rows);

    /**
     * 全表读取（约 5000 行，调用方在内存里查）。
     *
     * @return 全部行业映射
     */
    @Select("SELECT stock_code, industry, report_date FROM astock_industry")
    List<IndustryRow> findAll();

    /**
     * 单只股票的行业。
     *
     * @param stockCode 6 位代码
     * @return 行业名；没有返回 null
     */
    @Select("SELECT industry FROM astock_industry WHERE stock_code = #{stockCode}")
    String findIndustry(@Param("stockCode") String stockCode);
}
