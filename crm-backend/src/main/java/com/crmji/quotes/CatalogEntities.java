package com.crmji.quotes;

import com.crmji.shared.EntityDef;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.crmji.shared.Field.bool;
import static com.crmji.shared.Field.decimal;
import static com.crmji.shared.Field.text;
import static com.crmji.shared.Field.uuid;

/** Product catalogue and price books (SRS 5.6): plain declarative resources, served by the generic CRUD framework. */
@Configuration
public class CatalogEntities {
    @Bean EntityDef products() {
        return new EntityDef("products", "catalog.products", "product").events("product").sort("name ASC")
            .fields(text("sku").req().max(60).search().sort().filter(), text("name").req().max(200).search().sort(), text("description").max(2000),
                text("unit").max(30), decimal("unit_price").req().sort(), text("currency").max(3).filter(), decimal("tax_rate"), bool("active").filter());
    }

    @Bean EntityDef priceBooks() {
        return new EntityDef("price-books", "catalog.price_books", "product").events("price_book").sort("name ASC")
            .fields(text("name").req().max(120).search().sort(), text("currency").max(3), bool("active").filter(), text("description").max(1000))
            .extra("(SELECT count(*) FROM catalog.price_book_entries e WHERE e.price_book_id = t.id) AS entry_count");
    }

    @Bean EntityDef priceBookEntries() {
        return new EntityDef("price-book-entries", "catalog.price_book_entries", "product").sort("created_at ASC")
            .fields(uuid("price_book_id").req().imm().filter(), uuid("product_id").req().imm().filter(), decimal("unit_price").req())
            .extra("(SELECT p.name FROM catalog.products p WHERE p.id = t.product_id) AS product_name")
            .extra("(SELECT p.sku FROM catalog.products p WHERE p.id = t.product_id) AS sku");
    }
}
