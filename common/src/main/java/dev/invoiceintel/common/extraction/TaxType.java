package dev.invoiceintel.common.extraction;

/** Kind of tax on a line (specs.md §5.2). VAT, CST and service tax belong to the pre-GST regime. */
public enum TaxType {
  CGST,
  SGST,
  IGST,
  UTGST,
  CESS,
  VAT,
  CST,
  SERVICE_TAX
}
