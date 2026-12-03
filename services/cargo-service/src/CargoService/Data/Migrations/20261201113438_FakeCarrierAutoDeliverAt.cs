using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace CargoService.Data.Migrations
{
    /// <inheritdoc />
    public partial class FakeCarrierAutoDeliverAt : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.AddColumn<DateTimeOffset>(
                name: "auto_deliver_at",
                schema: "cargo",
                table: "fake_carrier_shipments",
                type: "timestamp with time zone",
                nullable: true);

            migrationBuilder.CreateIndex(
                name: "ix_fake_carrier_shipments_auto_deliver_at",
                schema: "cargo",
                table: "fake_carrier_shipments",
                column: "auto_deliver_at",
                filter: "auto_deliver_at IS NOT NULL AND status IN ('CREATED', 'IN_TRANSIT')");
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropIndex(
                name: "ix_fake_carrier_shipments_auto_deliver_at",
                schema: "cargo",
                table: "fake_carrier_shipments");

            migrationBuilder.DropColumn(
                name: "auto_deliver_at",
                schema: "cargo",
                table: "fake_carrier_shipments");
        }
    }
}
