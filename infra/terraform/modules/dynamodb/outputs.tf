output "table_prefix" {
  description = "Prefix value for SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX."
  value       = var.table_prefix
}

output "table_names" {
  description = "Table names by logical name."
  value = merge(
    { for k, t in local.durable_tables : k => t.name },
    { "query-session" = aws_dynamodb_table.session.name },
  )
}

output "table_arns" {
  description = "Table ARNs by logical name."
  value = merge(
    { for k, t in local.durable_tables : k => t.arn },
    { "query-session" = aws_dynamodb_table.session.arn },
  )
}

output "deletion_protection" {
  description = "Actual deletion_protection_enabled attribute of every table (the four durable tables and query-session), not the input variable."
  value = merge(
    { for k, t in local.durable_tables : k => t.deletion_protection_enabled },
    { "query-session" = aws_dynamodb_table.session.deletion_protection_enabled },
  )
}

output "protected" {
  description = "True when the durable tables are the prevent_destroy variant (derived from the resources that exist)."
  value       = length(aws_dynamodb_table.durable_protected) == 4
}
